# PC 시연 모드용 Java 서버 이미지. 서버용 apps/backend/Dockerfile(미리 만든 jar를 담음)과 달리
# PC에 Java가 없어도 되도록 이미지 안에서 jar를 만든다. 테스트는 CI에서 돌리므로 여기서는 빼고 만든다.
FROM eclipse-temurin:17-jdk AS build
WORKDIR /src
COPY . .
RUN chmod +x gradlew && ./gradlew bootJar --no-daemon -q -x test

FROM eclipse-temurin:17-jre
WORKDIR /app
RUN groupadd --system app && useradd --system --gid app app
COPY --from=build /src/build/libs/relayops-backend-*.jar /app/app.jar
USER app
EXPOSE 8080
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60"
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
