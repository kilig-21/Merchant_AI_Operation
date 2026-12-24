package org.example.merchant_ai_operation.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;


@Configuration
@EnableScheduling   //用定时任务功能。
public class RabbitMqConfig {

    /**
    * 异步订单队列+交换机
    * */
    //exchange机
    public static final String ORDER_EXCHANGE =  "ai.commerce.order.exchange";
    //延迟队列
    public static final String ORDER_DELAY_QUEUE = "ai.commerce.order.delay.queue";
    //关闭队列
    public static final String ORDER_CLOSE_QUEUE = "ai.commerce.order.close.queue";
    //失败/死信队列
    public static final String ORDER_FAILED_QUEUE = "ai.commerce.order.failed.queue";
    //通知队列
    public static final String ORDER_NOTIFY_QUEUE = "order.notify.queue";

    /**
    * 订单BINDING规则
    * */
    //创建订单队列
    public static final String ORDER_CREATED_KEY = "order.created";
    //关闭订单队列
    public static final String ORDER_CLOSE_KEY = "order.close";
    //失败消息队列
    public static final String ORDER_FAILED_KEY = "order.failed";


    //创建一个交换机
    @Bean
    public DirectExchange orderExchange(){
        return new DirectExchange(ORDER_EXCHANGE, true, false);
    }

    //延迟队列:订单创建后先进入这里，等待 30 分钟
    @Bean
    public Queue orderDelayQueue(){
        return QueueBuilder.durable(ORDER_DELAY_QUEUE)
                .withArgument("x-message-ttl", 30 * 60 * 1000)
                .withArgument("x-dead-letter-exchange", ORDER_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", ORDER_CLOSE_KEY)
                .build();
    }

    //关闭队列:延迟消息到期后,进入这里关闭订单
    @Bean
    public Queue orderCloseQueue() {
        return QueueBuilder.durable(ORDER_CLOSE_QUEUE)
                // 关单失败且消费者拒绝重新入队时，将消息转入失败队列。
                .withArgument("x-dead-letter-exchange", ORDER_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", ORDER_FAILED_KEY)
                .build();
    }

    //死信消息队列:处理失败的消息进入这里，方便后续排查。
    @Bean
    public Queue orderFailedQueue() {
        return QueueBuilder.durable(ORDER_FAILED_QUEUE)
                .build();
    }

    //通知队列:将消息转发通知商家
    @Bean
    public Queue orderNotifyQueue() {
        return QueueBuilder.durable(ORDER_NOTIFY_QUEUE)
                .build();
    }

    /**
     * Binding规则
     * */
    @Bean
    public Binding orderDelayBinding(
            Queue orderDelayQueue,
            DirectExchange orderExchange
    ) {
        return BindingBuilder
                .bind(orderDelayQueue)
                .to(orderExchange)
                .with(ORDER_CREATED_KEY);
    }

    @Bean
    public Binding orderCloseBinding(
            Queue orderCloseQueue,
            DirectExchange orderExchange
    ) {
        return BindingBuilder
                .bind(orderCloseQueue)
                .to(orderExchange)
                .with(ORDER_CLOSE_KEY);
    }

    @Bean
    public Binding orderFailedBinding(
            Queue orderFailedQueue,
            DirectExchange orderExchange
    ) {
        return BindingBuilder
                .bind(orderFailedQueue)
                .to(orderExchange)
                .with(ORDER_FAILED_KEY);
    }

    @Bean
    public Binding orderNotifyBinding(
            Queue orderNotifyQueue,
            DirectExchange orderExchange){
        return BindingBuilder
                .bind(orderNotifyQueue)
                .to(orderExchange)
                .with(ORDER_CREATED_KEY);
    }
    //<=============================促销抢购“异步建单”链路的通道=========================>

    //促销变量
    public static final String PROMOTION_EXCHANGE = "ai.commerce.promotion.exchange";
    public static final String PROMOTION_ORDER_CREATE_QUEUE = "ai.commerce.promotion.order.create.queue";
    public static final String PROMOTION_ORDER_CREATE_KEY = "promotion.order.create";

    //交换机
    @Bean
    public DirectExchange promotionExchange() {
        return new DirectExchange(PROMOTION_EXCHANGE, true, false);
    }

    //队列
    @Bean
    public Queue promotionOrderCreateQueue() {
        return QueueBuilder.durable(PROMOTION_ORDER_CREATE_QUEUE).build();
    }

    //Binding
    @Bean
    public Binding promotionOrderCreateBinding(
            Queue promotionOrderCreateQueue,
            DirectExchange promotionExchange
    ) {
        return BindingBuilder
                .bind(promotionOrderCreateQueue)
                .to(promotionExchange)
                .with(PROMOTION_ORDER_CREATE_KEY);
    }
}
