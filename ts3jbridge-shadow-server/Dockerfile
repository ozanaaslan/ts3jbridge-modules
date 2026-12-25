# First: mvn package -pl ts3jbridge-shadow-server -am     Then here: docker build -t shadow-server .
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY target/server/ ./
RUN useradd --system --uid 10001 shadowserver && mkdir /data && chown shadowserver /data
USER shadowserver
ENV SHADOW_DATA=/data JAVA_TOOL_OPTIONS=-Xmx256m
VOLUME /data
EXPOSE 9797/tcp 9797/udp
ENTRYPOINT ["java", "-jar", "shadow-server.jar"]
