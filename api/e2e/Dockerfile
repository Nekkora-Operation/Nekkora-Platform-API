# Imagem de EXECUCAO (E2E local) dos processos Platform e Portal: JRE 21, usuario sem privilegio, sem segredo
# embutido (tudo por ambiente). O jar vem do build Maven feito antes pelo run.sh (spring-boot repackage).
# SEGURANCA-001: base fixada pelo digest do indice multiarquitetura (linux/amd64 e linux/arm64; a EC2 e arm64), para a
# revisao sempre construir sobre a mesma imagem. Temurin 21.0.13.1+2 (27/11/2026, com a correcao do "java4shell",
# CVE-2026-114938) sobre Alpine 3.24.4. Para atualizar: trocar tag e digest juntos (docker buildx imagetools inspect).
FROM eclipse-temurin:21.0.13.1_2-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70
RUN addgroup -S nekkora && adduser -S -G nekkora -H nekkora
# pasta do armazenamento local de artefatos (so usada com NEKKORA_ARTEFATOS_DIR; um volume montado nela herda o dono)
RUN mkdir -p /var/lib/nekkora/artefatos && chown nekkora:nekkora /var/lib/nekkora/artefatos && chmod 700 /var/lib/nekkora/artefatos
# pasta dos resultados das execucoes remotas (so usada com NEKKORA_RESULTADOS_DIR; o gateway grava, a Platform le)
RUN mkdir -p /var/lib/nekkora/resultados && chown nekkora:nekkora /var/lib/nekkora/resultados && chmod 700 /var/lib/nekkora/resultados
ARG JAR
COPY --chown=root:root ${JAR} /app/app.jar
USER nekkora
# SEGURANCA-001 (ROB-07): heap = 60% do limite do container (antes, 75%). Na Platform (900 MiB), o heap de 75% (676 MiB)
# ficava todo comprometido: o Argon2 (4 x 64 MiB em blocos de 1 KiB) e promovido a geracao antiga e o Serial GC nao
# devolve memoria. Sobravam ~225 MiB para metaspace (~72), codigo compilado (~33), pilhas e buffers, e a memoria anonima
# chegou a 899,9 de 900 MiB, a um passo do OOM. O conjunto vivo medido e de ~56 MiB; 540 MiB cabem as 4 vagas do Argon2.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/app.jar"]
