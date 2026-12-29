# Multi-stage Dockerfile for CollabCommander (CMP180)
FROM eclipse-temurin:22-jdk-alpine AS build
WORKDIR /app
COPY src ./src
COPY lib ./lib
RUN mkdir -p target/classes \
 && find src/main/java -name '*.java' > sources.txt \
 && javac -encoding UTF-8 -d target/classes @sources.txt \
 && printf "Manifest-Version: 1.0\nMain-Class: com.collabcommander.server.ServerMain\nClass-Path: lib/mysql-connector-j-8.4.0.jar\n\n" > MANIFEST.MF \
 && jar cfm CollabCommander-1.0.0.jar MANIFEST.MF -C target/classes .

FROM eclipse-temurin:22-jre-alpine
WORKDIR /app
COPY --from=build /app/CollabCommander-1.0.0.jar ./CollabCommander-1.0.0.jar
COPY lib/mysql-connector-j-8.4.0.jar ./lib/mysql-connector-j-8.4.0.jar
COPY web ./web
COPY cert ./cert
COPY config/db.properties.example ./config/db.properties
RUN mkdir -p data/db data/workspace_files
EXPOSE 10000 8080 8081 9090 9876/udp 9888/udp
CMD ["java", "-Dfile.encoding=UTF-8", "-jar", "CollabCommander-1.0.0.jar"]
