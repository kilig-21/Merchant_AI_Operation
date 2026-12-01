FROM eclipse-temurin:21-jre-jammy
ARG SOURCE_REVISION=unknown
ARG SOURCE_FINGERPRINT=unknown
LABEL org.opencontainers.image.revision=$SOURCE_REVISION
LABEL app.source-fingerprint=$SOURCE_FINGERPRINT
WORKDIR /app
RUN useradd --system --create-home appuser
COPY server/target/Merchant_AI_Operation-0.0.1-SNAPSHOT.jar /app/app.jar
USER appuser
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
