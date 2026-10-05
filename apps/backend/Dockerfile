# RelayOps Java 서버 이미지.
# jar는 CI에서 `./gradlew bootJar`로 먼저 만든다(테스트를 통과한 같은 산출물을 이미지에 담기 위해).
FROM eclipse-temurin:17-jre
WORKDIR /app
RUN groupadd --system app && useradd --system --gid app app
COPY build/libs/relayops-backend-*.jar /app/app.jar
USER app
EXPOSE 8080
# 작은 서버(메모리 4GB)에서 세 서비스와 DB를 함께 띄우므로 힙 상한을 컨테이너 메모리 비율로 둔다.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60"
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
