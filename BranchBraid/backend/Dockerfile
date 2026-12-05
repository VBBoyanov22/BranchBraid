FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build/backend
COPY backend/pom.xml .
COPY backend/src src
COPY --chmod=0444 scripts/branchbraid-project-setup.py scripts/branchbraid-mcp-pair.py /build/scripts/
RUN mvn -B -ntp -DskipTests package

FROM eclipse-temurin:21-jre-noble AS runtime
RUN apt-get update && apt-get install -y --no-install-recommends git python3-venv ca-certificates && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY indexer/requirements.txt indexer/requirements.txt
RUN python3 -m venv /opt/indexer && /opt/indexer/bin/pip install --no-cache-dir -r indexer/requirements.txt
COPY indexer/*.py indexer/
COPY --from=build /build/backend/target/platform-*.jar platform.jar
RUN chmod 0755 /app /app/indexer && chmod 0444 /app/indexer/*.py
ENV BRANCHBRAID_INDEXER_SCRIPT=/app/indexer/snapshot.py BRANCHBRAID_INDEXER_PYTHON=/opt/indexer/bin/python BRANCHBRAID_BIND_ADDRESS=0.0.0.0
USER 10001:10001
RUN /opt/indexer/bin/python /app/indexer/snapshot.py --help > /dev/null
ENTRYPOINT ["java","-jar","/app/platform.jar"]

FROM runtime AS semantic
USER root
COPY embeddings/requirements.txt /app/embeddings/requirements.txt
RUN python3 -m venv /opt/embedding-venv && /opt/embedding-venv/bin/pip install --no-cache-dir -r /app/embeddings/requirements.txt
COPY embeddings/encode.py /app/embeddings/encode.py
RUN chmod 0755 /app/embeddings && chmod 0444 /app/embeddings/encode.py
ENV BRANCHBRAID_SEMANTIC_PYTHON=/opt/embedding-venv/bin/python BRANCHBRAID_SEMANTIC_SCRIPT=/app/embeddings/encode.py BRANCHBRAID_SEMANTIC_MODEL=/models/e5
USER 10001:10001

RUN test -r /app/embeddings/encode.py

# Default builds stay on the original lightweight runtime.
FROM runtime AS standard
