# Višestepena izgradnja (CP1 §31, Project_Info §15/§23/§25). NEPROVERENO u razvojnom okruženju bez Dockera.
# Fiksiranje verzija: slike se mogu zameniti (npr. po digest-u) preko --build-arg JDK_IMAGE / JRE_IMAGE.
ARG JDK_IMAGE=maven:3.9.9-eclipse-temurin-21
ARG JRE_IMAGE=eclipse-temurin:21-jre

# ---- 1. izgradnja: Maven + JDK 21 (testovi se ovde ne izvršavaju; vidi ./mvnw test)
FROM ${JDK_IMAGE} AS build
WORKDIR /src
COPY pom.xml ./
COPY src ./src
RUN mvn -B -ntp -q -Dmaven.test.skip=true package \
 && cp target/dlsm-engine-*.jar /tmp/dlsm.jar

# ---- 2. zajednička osnova izvršavanja: JRE 21, korisnik koji nije root
FROM ${JRE_IMAGE} AS runtime
RUN groupadd --system --gid 10001 dlsm \
 && useradd --system --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin dlsm \
 && mkdir -p /var/lib/dlsm /work/reports \
 && chown -R 10001:10001 /var/lib/dlsm /work
COPY --from=build /tmp/dlsm.jar /opt/dlsm/dlsm.jar
USER 10001:10001
WORKDIR /work

# ---- 3. servis `standalone`
# JVM podešavanja za budžet od 20 s do spremnosti: SerialGC (najmanji start i memorija za jedan mali proces),
# TieredStopAtLevel=1 (samo C1: brže zagrevanje, a ovo nije takmičenje u performansama), ExitOnOutOfMemoryError
# (proces ne ostaje upola živ), MaxRAMPercentage=60 (heap prati ograničenje kontejnera).
# Exec forma: java je PID 1 i prima SIGTERM (uredno gašenje, izlazni kod 0); SIGKILL je podržan način prekida.
FROM runtime AS standalone
ENV NODE_ID=standalone \
    DATA_DIR=/var/lib/dlsm \
    PUBLIC_PORT=8080 \
    ADMIN_PORT=8082
EXPOSE 8080 8082
# Slika nema curl: provera spremnosti je mala Java ulazna tačka (izlazni kod 0 samo ako je /health/ready 200).
HEALTHCHECK --interval=2s --timeout=5s --start-period=20s --retries=5 \
  CMD ["java", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Xmx32m", "-cp", "/opt/dlsm/dlsm.jar", "dlsm.server.HealthProbe"]
ENTRYPOINT ["java", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:+ExitOnOutOfMemoryError", "-XX:MaxRAMPercentage=60", "-cp", "/opt/dlsm/dlsm.jar", "dlsm.server.Main"]

# ---- 4. izvršavač studentskih testova (isti jar; procesi deca koriste isti produkcioni kod)
FROM runtime AS student-tests
ENV REPORTS_DIR=/work/reports
ENTRYPOINT ["java", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:+ExitOnOutOfMemoryError", "-cp", "/opt/dlsm/dlsm.jar", "dlsm.studenttests.Main"]
