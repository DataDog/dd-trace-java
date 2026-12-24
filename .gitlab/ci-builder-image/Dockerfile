ARG BASE_IMAGE
ARG CA_IMAGE
FROM ${CA_IMAGE} AS certificates
FROM ${BASE_IMAGE}

USER root

COPY --from=certificates /certs/ /usr/local/share/ca-certificates/datadog/

RUN --mount=type=bind,source=Certificates.java,target=/tmp/Certificates.java \
    chmod -R go-w /usr/local/share/ca-certificates/datadog \
    && update-ca-certificates \
    && mkdir /tmp/ci-builder-certificates \
    && "$JAVA_8_HOME/bin/javac" -source 7 -target 7 -d /tmp/ci-builder-certificates /tmp/Certificates.java \
    && "$JAVA_25_HOME/bin/java" -cp /tmp/ci-builder-certificates Certificates install \
    && rm -rf /tmp/ci-builder-certificates

USER non-root-user
