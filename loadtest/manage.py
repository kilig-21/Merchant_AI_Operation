"""Isolated promotion load tests. Python standard library only; run from any directory."""
import argparse
import concurrent.futures
import datetime as dt
import hashlib
import json
import math
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parent.parent
LOCAL = ROOT / 'loadtest' / '.local'
RESULTS = ROOT / 'loadtest' / 'results'
ENV = ROOT / 'deploy' / 'load-test' / '.env'
COMPOSE = ROOT / 'deploy' / 'docker-compose.load-test.yml'
PROJECT = 'merchant-load-test'
BASE = 'http://127.0.0.1:28080'
DB = 'ai_commerce_load_test'
BRANCH = 'codex/promotion-load-test'
PORTS = (23307, 26379, 25673, 25674, 28080)
TENANT = 9400000000002
MERCHANT = 9400000000001
CONSUMER_BASE = 9300000000000
ACCOUNT_COUNT = 10000
TZ = dt.timezone(dt.timedelta(hours=8))
# Ignore system HTTP proxies for local APIs.
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def command(args, *, input_text=None, capture=True, check=True, cwd=ROOT):
    result = subprocess.run([str(a) for a in args], cwd=cwd, input=input_text,
                            text=True, encoding='utf-8', errors='replace',
                            stdout=subprocess.PIPE if capture else None,
                            stderr=subprocess.PIPE if capture else None)
    if check and result.returncode:
        raise RuntimeError(f'Command failed ({result.returncode}): {args[0]}\n'
                           f'{(result.stderr or result.stdout or "See output above")[-3000:]}')
    return result


def compose(*args, **kwargs):
    if not ENV.exists():
        raise RuntimeError('Environment not created. Run: python loadtest/manage.py start')
    return command(['docker', 'compose', '--project-name', PROJECT, '--env-file', ENV,
                    '-f', COMPOSE, *args], **kwargs)


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix('.tmp')
    temporary.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding='utf-8')
    temporary.replace(path)


def api(path, payload=None, token=None):
    headers = {'Content-Type': 'application/json'}
    if token:
        headers['Authorization'] = f'Bearer {token}'
    request = urllib.request.Request(BASE + path, headers=headers,
        data=None if payload is None else json.dumps(payload).encode('utf-8'))
    try:
        with HTTP.open(request, timeout=30) as response:
            body = json.load(response)
    except urllib.error.HTTPError as error:
        try:
            message = json.load(error).get('message', 'HTTP error')
        except (ValueError, AttributeError):
            message = 'HTTP error'
        raise RuntimeError(f'{path}: HTTP {error.code}, {message}') from None
    if body.get('code') != 0:
        raise RuntimeError(f'{path}: business error {body.get("code")}, {body.get("message")}')
    return body.get('data')


def sql(statement):
    result = compose('exec', '-T', 'mysql', 'sh', '-c',
        'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot --default-character-set=utf8mb4 '
        f'--batch --raw --skip-column-names {DB}', input_text=statement)
    return result.stdout.strip()


def require_branch():
    branch = command(['git', 'branch', '--show-current']).stdout.strip()
    if branch != BRANCH:
        raise RuntimeError(f'Run on {BRANCH}; current branch is {branch}')


def require_isolation():
    # Inspect only this compose project's server; never accept an arbitrary target URL.
    server_id = compose('ps', '-q', 'server').stdout.strip()
    if not server_id:
        raise RuntimeError('Isolated server is not running')
    info = json.loads(command(['docker', 'inspect', server_id]).stdout)[0]
    labels = info['Config']['Labels']
    env = dict(entry.split('=', 1) for entry in info['Config']['Env'] if '=' in entry)
    if labels.get('com.docker.compose.project') != PROJECT:
        raise RuntimeError('Wrong compose project')
    expected = f'jdbc:mysql://mysql:3306/{DB}?'
    if not env.get('SPRING_DATASOURCE_URL', '').startswith(expected):
        raise RuntimeError('Server is not connected to the isolated database')
    if sql('SELECT DATABASE();') != DB:
        raise RuntimeError('Wrong database; refusing test writes')


def wait_ready(seconds=180):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            with HTTP.open(BASE + '/actuator/health', timeout=3) as response:
                if json.load(response).get('status') == 'UP':
                    return
        except (OSError, ValueError):
            pass
        time.sleep(2)
    raise RuntimeError('Backend did not become healthy. Inspect: manage.py status')


def start(_):
    require_branch()
    LOCAL.mkdir(parents=True, exist_ok=True)
    RESULTS.mkdir(parents=True, exist_ok=True)
    if not ENV.exists():
        ENV.write_text('\n'.join(f'{key}={secrets.token_hex(24)}' for key in
            ('LOAD_MYSQL_PASSWORD', 'LOAD_RABBIT_PASSWORD', 'LOAD_JWT_SECRET')) + '\n', encoding='utf-8')
    running = compose('ps', '--status', 'running', '-q').stdout.strip()
    if not running:
        for port in PORTS:
            with socket.socket() as sock:
                try:
                    sock.bind(('127.0.0.1', port))
                except OSError:
                    raise RuntimeError(f'Port {port} unavailable; no services started') from None
    maven = shutil.which('mvn') or shutil.which('mvn.cmd')
    if not maven:
        raise RuntimeError('Maven not found on PATH')
    print('Building current backend for the isolated environment...', flush=True)
    command([maven, '-B', '-DskipTests', 'package'], cwd=ROOT / 'server', capture=False)
    os.environ['LOAD_SOURCE_REVISION'] = command(['git', 'rev-parse', 'HEAD']).stdout.strip()
    source_hash = hashlib.sha256()
    for name in sorted(command(['git', 'ls-files', 'server/src/main', 'server/pom.xml']).stdout.splitlines()):
        source_hash.update(name.encode('utf-8') + b'\0' + (ROOT / name).read_bytes())
    os.environ['LOAD_SOURCE_FINGERPRINT'] = source_hash.hexdigest()
    compose('up', '-d', '--build', '--wait', '--wait-timeout', '240', capture=False)
    wait_ready()
    require_isolation()
    print(f'Isolated environment ready: {BASE}', flush=True)


def ensure_accounts():
    account_file = LOCAL / 'accounts.json'
    if account_file.exists():
        password = json.loads(account_file.read_text(encoding='utf-8'))['password']
    else:
        password = secrets.token_hex(12)
    seed_name = 'load_seed_' + secrets.token_hex(6)
    # Obtain a BCrypt hash through the real registration API, then bulk-create identities.
    api('/api/auth/register', {'username': seed_name, 'password': password})
    password_hash = sql(f"SELECT password_hash FROM sys_user WHERE username='{seed_name}';")
    if not re.fullmatch(r'\$2[aby]\$\d\d\$[./A-Za-z0-9]{53}', password_hash):
        raise RuntimeError('Unexpected BCrypt hash from registration')
    # Refuse collisions rather than overwrite any unrelated account.
    collisions = sql(f"""SELECT COUNT(*) FROM sys_user WHERE
        (id BETWEEN {CONSUMER_BASE + 1} AND {CONSUMER_BASE + ACCOUNT_COUNT}
         AND username <> CONCAT('load_consumer_', LPAD(id - {CONSUMER_BASE}, 5, '0')))
        OR (id={MERCHANT} AND username <> 'load_merchant');""")
    if collisions != '0':
        raise RuntimeError('Reserved account IDs collide with existing data')
    statements = [f"INSERT IGNORE INTO tenant(id,name,status) VALUES({TENANT},'Load test merchant',1);"]
    for offset in range(0, ACCOUNT_COUNT, 500):
        values = ','.join(f"({CONSUMER_BASE+i},NULL,'load_consumer_{i:05d}',"
            f"'{password_hash}','CONSUMER',1)" for i in range(offset + 1, min(offset + 500, ACCOUNT_COUNT) + 1))
        statements.append('INSERT INTO sys_user(id,tenant_id,username,password_hash,user_type,status) '
            f'VALUES {values} ON DUPLICATE KEY UPDATE password_hash=VALUES(password_hash),status=1;')
    statements.append('INSERT INTO sys_user(id,tenant_id,username,password_hash,user_type,status) '
        f"VALUES({MERCHANT},{TENANT},'load_merchant','{password_hash}','MERCHANT_ADMIN',1) "
        'ON DUPLICATE KEY UPDATE password_hash=VALUES(password_hash),status=1;')
    sql('START TRANSACTION;\n' + '\n'.join(statements) + '\nCOMMIT;')
    count = int(sql(f'SELECT COUNT(*) FROM sys_user WHERE id BETWEEN {CONSUMER_BASE+1} AND {CONSUMER_BASE+ACCOUNT_COUNT};'))
    if count != ACCOUNT_COUNT:
        raise RuntimeError('Account preparation incomplete')
    write_json(account_file, {'password': password, 'accountCount': count})
    return password


def prepare(args):
    require_branch()
    require_isolation()
    print('Preparing 10,000 isolated accounts; logging in selected users...', flush=True)
    password = ensure_accounts()

    def login(index):
        username = f'load_consumer_{index:05d}'
        response = api('/api/auth/login', {'username': username, 'password': password})
        if response['user']['id'] != CONSUMER_BASE + index:
            raise RuntimeError('Login returned wrong consumer identity')
        return {'id': CONSUMER_BASE + index, 'token': response['accessToken']}

    login_file = LOCAL / 'logins.json'
    cached = json.loads(login_file.read_text(encoding='utf-8')) if login_file.exists() else {}
    password_tag = hashlib.sha256(password.encode('utf-8')).hexdigest()
    if (args.reuse_logins and cached.get('passwordTag') == password_tag and
        cached.get('tokenExpiresAt', 0) > (time.time()+600)*1000 and
        len(cached.get('users', [])) >= args.users):
        users = cached['users'][:args.users]
        token_expires = cached['tokenExpiresAt']
        print(f'Reusing {len(users)} unexpired tokens previously obtained by real login', flush=True)
    else:
        token_expires = int((time.time()+7200)*1000)
        users = []
        if (args.reuse_logins and cached.get('passwordTag') == password_tag and
            cached.get('tokenExpiresAt', 0) > (time.time()+600)*1000):
            users = cached.get('users', [])[:args.users]
            token_expires = min(token_expires, cached['tokenExpiresAt'])
            print(f'Reusing {len(users)} logins; obtaining {args.users-len(users)} additional identities', flush=True)
        with concurrent.futures.ThreadPoolExecutor(max_workers=args.login_workers) as executor:
            for user in executor.map(login, range(len(users)+1, args.users + 1)):
                users.append(user)
                if len(users) % 500 == 0:
                    print(f'Logged in {len(users)}/{args.users} consumers', flush=True)
        write_json(login_file, {'passwordTag': password_tag, 'tokenExpiresAt': token_expires, 'users': users})
    merchant = api('/api/auth/login', {'username': 'load_merchant', 'password': password})['accessToken']
    # Each round gets a new SKU and activity, so previous limits and deduplication keys cannot interfere.
    sku = int(time.time_ns() // 1000000)
    sql(f"""START TRANSACTION;
        INSERT INTO product_spu(id,tenant_id,name,status) VALUES({sku},{TENANT},'Load round {sku}','ON_SALE');
        INSERT INTO product_sku(id,tenant_id,spu_id,sku_name,sale_price,available_stock,status)
        VALUES({sku},{TENANT},{sku},'Load SKU {sku}',99.00,{args.stock},'ON_SALE'); COMMIT;""")
    start_at = dt.datetime.now(TZ).replace(microsecond=0) + dt.timedelta(seconds=8)
    end_at = start_at + dt.timedelta(hours=1)
    run_id = dt.datetime.now(TZ).strftime('%Y%m%d-%H%M%S') + '-' + secrets.token_hex(3)
    activity = api('/api/merchant/promotions', {'name': 'Load ' + run_id,
        'startAt': start_at.replace(tzinfo=None).isoformat(), 'endAt': end_at.replace(tzinfo=None).isoformat(),
        'skuId': sku, 'activityPrice': 49.00, 'stockTotal': args.stock, 'limitPerUser': 1}, merchant)
    api(f'/api/merchant/promotions/{activity}/preheat', {}, merchant)
    item = int(sql(f'SELECT id FROM promotion_items WHERE activity_id={int(activity)} AND tenant_id={TENANT};'))
    redis_stock = compose('exec', '-T', 'redis', 'redis-cli', '--raw', 'GET',
                          f'promotion:item:{{{item}}}:stock:v1').stdout.strip()
    if int(redis_stock) != args.stock:
        raise RuntimeError('Preheated Redis stock mismatch')
    metadata = {'runId': run_id, 'usersCount': args.users, 'stock': args.stock,
        'activityId': int(activity), 'itemId': item, 'skuId': sku, 'tenantId': TENANT,
        'startAtEpochMs': int(start_at.timestamp()*1000), 'endAtEpochMs': int(end_at.timestamp()*1000),
        'tokenExpiresAt': token_expires,
        'baselineCommit': command(['git', 'rev-parse', 'HEAD']).stdout.strip()}
    directory = LOCAL / 'fixtures' / run_id
    write_json(directory / 'fixture.json', metadata)
    write_json(directory / 'users.json', users)
    write_json(LOCAL / 'latest.json', {'runId': run_id})
    print(f'Ready: {run_id}, users={args.users}, stock={args.stock}, activity={activity}', flush=True)


def fixture(run_id=None):
    if run_id is None:
        run_id = json.loads((LOCAL / 'latest.json').read_text(encoding='utf-8'))['runId']
    if not re.fullmatch(r'\d{8}-\d{6}-[a-f0-9]{6}', run_id):
        raise RuntimeError('Invalid run ID')
    value = json.loads((LOCAL / 'fixtures' / run_id / 'fixture.json').read_text(encoding='utf-8'))
    if value['runId'] != run_id or value['tenantId'] != TENANT:
        raise RuntimeError('Wrong test fixture')
    return value


def snapshot(meta):
    a = int(meta['activityId'])
    query = f"""SELECT JSON_OBJECT(
      'reservations',COUNT(*),'reservedQuantity',COALESCE(SUM(quantity),0),
      'created',COALESCE(SUM(status='ORDER_CREATED'),0),
      'pending',COALESCE(SUM(status='PENDING_ORDER'),0),
      'failedOrCompensated',COALESCE(SUM(status IN ('FAILED','COMPENSATED')),0),
      'orders',(SELECT COUNT(DISTINCT o.id) FROM commerce_order o JOIN promotion_reservations r ON r.order_id=o.id WHERE r.activity_id={a}),
      'brokenOrders',(SELECT COUNT(*) FROM promotion_reservations r LEFT JOIN commerce_order o ON o.id=r.order_id WHERE r.activity_id={a} AND r.status='ORDER_CREATED' AND
        (o.id IS NULL OR o.consumer_id<>r.consumer_id OR o.tenant_id<>r.tenant_id OR o.total_amount<>r.unit_price_snapshot*r.quantity)),
      'orderItems',(SELECT COUNT(*) FROM commerce_order_item WHERE sku_id={int(meta['skuId'])}),
      'orderQuantity',(SELECT COALESCE(SUM(quantity),0) FROM commerce_order_item WHERE sku_id={int(meta['skuId'])}),
      'badItems',(SELECT COUNT(*) FROM commerce_order_item i LEFT JOIN promotion_reservations r ON r.order_id=i.order_id AND r.activity_id={a}
        WHERE i.sku_id={int(meta['skuId'])} AND (r.id IS NULL OR i.quantity<>r.quantity OR i.sale_price<>r.unit_price_snapshot)),
      'limitViolations',(SELECT COUNT(*) FROM (SELECT consumer_id FROM promotion_reservations WHERE activity_id={a} GROUP BY consumer_id HAVING SUM(quantity)>1) x),
      'outbox',(SELECT COUNT(*) FROM outbox_events e JOIN promotion_reservations r ON e.aggregate_id=r.id
        WHERE r.activity_id={a} AND e.aggregate_type='PROMOTION_RESERVATION' AND e.event_type='PROMOTION_ORDER_CREATE'),
      'outboxPending',(SELECT COUNT(*) FROM outbox_events e JOIN promotion_reservations r ON e.aggregate_id=r.id
        WHERE r.activity_id={a} AND e.aggregate_type='PROMOTION_RESERVATION' AND e.event_type='PROMOTION_ORDER_CREATE' AND e.status<>'PUBLISHED'),
      'mysqlRemaining',(SELECT stock_available FROM promotion_items WHERE id={int(meta['itemId'])}),
      'oldestPendingSeconds',COALESCE(MAX(IF(status='PENDING_ORDER',TIMESTAMPDIFF(SECOND,created_at,NOW()),NULL)),0))
      FROM promotion_reservations WHERE activity_id={a};"""
    result = json.loads(sql(query))
    result['redisRemaining'] = int(compose('exec', '-T', 'redis', 'redis-cli', '--raw', 'GET',
        f"promotion:item:{{{int(meta['itemId'])}}}:stock:v1").stdout.strip())
    return result


def metric(summary, name, field, default=0):
    return summary.get('metrics', {}).get(name, {}).get('values', {}).get(field, default)


def verify(args, *, meta=None):
    require_isolation()
    meta = meta or fixture(args.run_id)
    directory = RESULTS / meta['runId']
    summary_file = directory / 'k6-summary.json'
    if not summary_file.exists():
        raise RuntimeError('No k6 summary for this round; run the test first')
    summary = json.loads(summary_file.read_text(encoding='utf-8'))
    deadline = time.monotonic() + args.wait
    timeline = []
    while True:
        state = snapshot(meta)
        timeline.append({'observedAt': dt.datetime.now(TZ).isoformat(), **state})
        print(f"Reconcile: created={state['created']}, pending={state['pending']}, outboxPending={state['outboxPending']}", flush=True)
        if (state['pending'] == 0 and state['outboxPending'] == 0) or time.monotonic() >= deadline:
            break
        time.sleep(3)
    latencies = [float(row) for row in sql(f"SELECT TIMESTAMPDIFF(MICROSECOND,created_at,updated_at)/1000000 FROM promotion_reservations WHERE activity_id={int(meta['activityId'])} AND status='ORDER_CREATED' ORDER BY updated_at-created_at;").splitlines()]
    latencies.sort()
    queues_raw = compose('exec', '-T', 'rabbitmq', 'rabbitmqctl', 'list_queues',
        'name', 'messages_ready', 'messages_unacknowledged', '--quiet').stdout
    queues = []
    for row in queues_raw.splitlines():
        fields = row.split()
        if len(fields) == 3 and fields[0] == 'ai.commerce.promotion.order.create.queue':
            queues.append({'name': fields[0], 'ready': int(fields[1]), 'unacknowledged': int(fields[2])})
    expected = min(meta['usersCount'], meta['stock'])
    failures = []
    if metric(summary, 'reserve_sent', 'count') != meta['usersCount']:
        failures.append('Actual admission requests differ from planned users')
    if metric(summary, 'dropped_iterations', 'count'):
        failures.append('Load generator dropped iterations; capacity conclusion invalid')
    if metric(summary, 'business_or_transport_failure', 'rate', 1) >= .001:
        failures.append('Unexpected API/business/transport failure rate exceeded 0.1%')
    if metric(summary, 'reserve_accepted', 'count') != expected:
        failures.append('Accepted unique qualifications differ from expected stock allocation')
    for name in ('reservations', 'reservedQuantity', 'created', 'orders', 'orderItems', 'orderQuantity', 'outbox'):
        if state[name] != expected:
            failures.append(f'{name}: expected {expected}, got {state[name]}')
    for name in ('pending', 'failedOrCompensated', 'brokenOrders', 'badItems', 'limitViolations', 'outboxPending'):
        if state[name]:
            failures.append(f'{name} is nonzero: {state[name]}')
    for name in ('mysqlRemaining', 'redisRemaining'):
        if state[name] != meta['stock'] - expected:
            failures.append(f'{name} does not balance against initial stock')
    if len(queues) != 1 or any(q['ready'] or q['unacknowledged'] for q in queues):
        failures.append('Promotion queue is missing or has not drained')
    p99 = latencies[max(0, math.ceil(len(latencies)*.99)-1)] if latencies else None
    maximum = max(latencies) if latencies else None
    if p99 is None or p99 > 30 or maximum > 60:
        failures.append('Order creation SLO failed: p99 > 30s or max > 60s, or no orders')
    threshold_failures = [name for name, value in summary.get('metrics', {}).items()
        if any(not threshold['ok'] for threshold in value.get('thresholds', {}).values())]
    if threshold_failures:
        failures.append('k6 thresholds failed: ' + ', '.join(threshold_failures))
    report = {'passed': not failures, 'failures': failures, 'fixture': meta,
        'finalState': state, 'queues': queues, 'orderLatencySeconds': {'p99': p99, 'max': maximum,
        'precision': 'database timestamps have one-second resolution; measured from qualification insert'},
        'timeline': timeline, 'thresholdFailures': threshold_failures}
    write_json(directory / 'reconciliation.json', report)
    print(json.dumps({k: report[k] for k in ('passed', 'failures', 'finalState', 'orderLatencySeconds')}, ensure_ascii=False, indent=2), flush=True)
    return not failures


def run(args):
    require_branch()
    require_isolation()
    meta = fixture(args.run_id)
    if meta.get('startedAt'):
        raise RuntimeError('This activity has already been tested. Prepare a new round to avoid duplicate/limit pollution')
    if time.time()*1000 >= meta['tokenExpiresAt'] - 60000:
        raise RuntimeError('Tokens expired; prepare again')
    if time.time()*1000 + args.window_seconds*1000 >= meta['endAtEpochMs']:
        raise RuntimeError('Activity expired or too close to expiry; prepare again')
    if snapshot(meta)['reservations'] != 0:
        raise RuntimeError('Activity already has reservations; prepare a fresh round')
    directory = RESULTS / meta['runId']
    directory.mkdir(parents=True, exist_ok=True)
    meta.update({'startedAt': dt.datetime.now(TZ).isoformat(), 'windowSeconds': args.window_seconds,
                 'poll': args.poll, 'pollAttempts': args.poll_attempts, 'retry': args.retry})
    write_json(LOCAL / 'fixtures' / meta['runId'] / 'fixture.json', meta)
    write_json(directory / 'run.json', meta)
    initial = args.vus or (meta['usersCount'] if args.poll else min(meta['usersCount'], 1000))
    if initial > meta['usersCount']:
        raise RuntimeError('--vus must not exceed selected users')
    # All traffic stays on the isolated compose network; no host-network or live target override.
    result = compose('run', '--rm', '--no-deps', '-e', f"FIXTURE_FILE=/fixtures/fixtures/{meta['runId']}/fixture.json",
        '-e', f"USERS_FILE=/fixtures/fixtures/{meta['runId']}/users.json", '-e', f'WINDOW_SECONDS={args.window_seconds}',
        '-e', f'VUS={initial}', '-e', f'POLL={str(args.poll).lower()}',
        '-e', f'POLL_ATTEMPTS={args.poll_attempts}', '-e', f'RETRY={str(args.retry).lower()}',
        'k6', 'run', '/scripts/promotion.js', capture=False, check=False)
    meta['k6ExitCode'] = result.returncode
    meta['finishedAt'] = dt.datetime.now(TZ).isoformat()
    server_id = compose('ps', '-q', 'server').stdout.strip()
    meta['serverImageId'] = json.loads(command(['docker', 'inspect', server_id]).stdout)[0]['Image']
    image = json.loads(command(['docker', 'image', 'inspect', meta['serverImageId']]).stdout)[0]
    meta['buildSourceFingerprint'] = image['Config']['Labels'].get('app.source-fingerprint', 'original baseline')
    meta['k6ImageId'] = json.loads(command(['docker', 'image', 'inspect', 'grafana/k6:1.3.0']).stdout)[0]['Id']
    meta['machine'] = json.loads(command(['docker', 'info', '--format', '{{json .}}']).stdout)
    # Record resources, not daemon configuration or credentials.
    meta['machine'] = {key: meta['machine'].get(key) for key in ('NCPU', 'MemTotal', 'OSType', 'Architecture', 'ServerVersion')}
    write_json(directory / 'run.json', meta)
    ok = verify(args, meta=meta)
    return ok and result.returncode == 0


def status(_):
    compose('ps', '-a', capture=False)
    compose('logs', '--tail', '15', 'server', capture=False)


def stop(_):
    compose('stop', capture=False)
    print('Only merchant-load-test stopped; its data volumes were retained')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest='action', required=True)
    for name in ('start', 'status', 'stop'):
        actions.add_parser(name)
    preparation = actions.add_parser('prepare')
    preparation.add_argument('--users', type=int, default=20)
    preparation.add_argument('--stock', type=int, default=20)
    preparation.add_argument('--login-workers', type=int, default=4)
    preparation.add_argument('--reuse-logins', action='store_true', help='Reuse unexpired real-login tokens between independent activities')
    execution = actions.add_parser('run')
    execution.add_argument('--window-seconds', type=int, default=2)
    execution.add_argument('--vus', type=int)
    execution.add_argument('--poll', action='store_true')
    execution.add_argument('--retry', action='store_true')
    execution.add_argument('--poll-attempts', type=int, default=10)
    execution.add_argument('--run-id')
    execution.add_argument('--wait', type=int, default=120)
    checking = actions.add_parser('verify')
    checking.add_argument('--run-id')
    checking.add_argument('--wait', type=int, default=120)
    args = parser.parse_args()
    if args.action == 'prepare' and not (1 <= args.users <= ACCOUNT_COUNT and 1 <= args.stock <= ACCOUNT_COUNT and 1 <= args.login_workers <= 16):
        parser.error('users/stock must be 1..10000; login-workers must be 1..16')
    if args.action == 'run' and (args.window_seconds < 1 or args.poll_attempts < 1 or (args.vus is not None and args.vus < 1)):
        parser.error('window-seconds/poll-attempts/vus must be positive')
    if hasattr(args, 'wait') and args.wait < 0:
        parser.error('wait must not be negative')
    LOCAL.mkdir(parents=True, exist_ok=True)
    lock = LOCAL / 'command.lock'
    try:
        fd = os.open(lock, os.O_CREAT | os.O_EXCL | os.O_WRONLY)
    except FileExistsError:
        raise RuntimeError('Another load-test command is active (or its command.lock remains after interruption)') from None
    try:
        os.write(fd, str(os.getpid()).encode('ascii'))
        os.close(fd)
        outcome = globals()[args.action](args)
        return 1 if outcome is False else 0
    finally:
        lock.unlink(missing_ok=True)


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (RuntimeError, OSError, ValueError, KeyError) as exc:
        print(f'ERROR: {exc}', file=sys.stderr)
        sys.exit(1)
