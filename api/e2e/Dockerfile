# Imagem de EXECUCAO (E2E local) dos processos Platform e Portal: JRE 21, usuario sem privilegio, sem segredo
# embutido (tudo por ambiente). O jar vem do build Maven feito antes pelo run.sh (spring-boot repackage).
FROM eclipse-temurin:21-jre-alpine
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
