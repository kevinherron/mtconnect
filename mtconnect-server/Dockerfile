# Build the standalone distribution with Maven before building this image.
FROM eclipse-temurin:17-jre-noble@sha256:115348f555cbf3025f5e4815e942538d642038a74976b6236cd6130f3b039004

WORKDIR /opt/mtconnect/lib
COPY --chmod=0644 target/lib/*.jar ./
WORKDIR /opt/mtconnect
COPY --chmod=0644 target/mtconnect-server.jar ./

# Only the identity and trust directories need to be writable.
RUN install -d -m 0700 -o 10001 -g 10001 /data/security
COPY --chmod=0644 docker/server.conf /data/server.conf
USER 10001:10001
EXPOSE 4840/tcp
ENTRYPOINT ["java", "-jar", "mtconnect-server.jar", "/data"]
