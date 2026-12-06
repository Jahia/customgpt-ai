#!/bin/bash
# Creates, once per volume, the TLS material of the CustomGPT mock:
#   - customgpt-mock.p12: the key and certificate the mock serves https with (host name customgpt-mock);
#   - truststore.jks: the JDK's default trust store plus that certificate, for the Jahia JVM.
# Run in the Jahia image, which carries the keytool of the JVM that has to trust the certificate.
set -euo pipefail

CERTS_DIR="${CERTS_DIR:-/customgpt-certs}"
STORE_PASSWORD="${MOCK_KEYSTORE_PASSWORD:-changeit}"
MOCK_HOST="${MOCK_HOST:-customgpt-mock}"
KEYTOOL="${JAVA_HOME:-/opt/java/jdk}/bin/keytool"
CACERTS="${JAVA_HOME:-/opt/java/jdk}/lib/security/cacerts"

if [[ -s "${CERTS_DIR}/customgpt-mock.p12" && -s "${CERTS_DIR}/truststore.jks" ]]; then
    echo "CustomGPT mock certificates already present in ${CERTS_DIR}"
    exit 0
fi

mkdir -p "${CERTS_DIR}"
rm -f "${CERTS_DIR}/customgpt-mock.p12" "${CERTS_DIR}/customgpt-mock.crt" "${CERTS_DIR}/truststore.jks"

# AES and SHA-256 for the PKCS#12 file, so that Node's OpenSSL 3 reads it without its legacy provider.
"${KEYTOOL}" \
    -J-Dkeystore.pkcs12.certProtectionAlgorithm=PBEWithHmacSHA256AndAES_256 \
    -J-Dkeystore.pkcs12.keyProtectionAlgorithm=PBEWithHmacSHA256AndAES_256 \
    -J-Dkeystore.pkcs12.macAlgorithm=HmacPBESHA256 \
    -genkeypair -noprompt \
    -alias "${MOCK_HOST}" -keyalg RSA -keysize 2048 -validity 3650 \
    -dname "CN=${MOCK_HOST}" -ext "SAN=dns:${MOCK_HOST}" \
    -storetype PKCS12 -keystore "${CERTS_DIR}/customgpt-mock.p12" \
    -storepass "${STORE_PASSWORD}" -keypass "${STORE_PASSWORD}"

"${KEYTOOL}" -exportcert -rfc -alias "${MOCK_HOST}" \
    -keystore "${CERTS_DIR}/customgpt-mock.p12" -storepass "${STORE_PASSWORD}" \
    -file "${CERTS_DIR}/customgpt-mock.crt"

cp "${CACERTS}" "${CERTS_DIR}/truststore.jks"
chmod u+w "${CERTS_DIR}/truststore.jks"
"${KEYTOOL}" -importcert -noprompt -alias "${MOCK_HOST}" \
    -file "${CERTS_DIR}/customgpt-mock.crt" \
    -keystore "${CERTS_DIR}/truststore.jks" -storepass changeit

chmod 644 "${CERTS_DIR}"/*
echo "CustomGPT mock certificates written to ${CERTS_DIR}"
