#!/bin/sh
# e2e-24 (unit r32-export, compose.export.yml service export-certs): the TLS material of one stack, made fresh in the
# stack's export_certs volume by the e2e image's own openssl and keytool, then the service exits.
#
#   ca.crt                 a certificate authority made for this stack only (its key is deleted at the end)
#   export-db.crt/.key     PostgreSQL's server certificate: CN and the only subjectAltName DNS:export-db, so the
#                          service's second network alias export-db-alias is NOT in it (the verify-full hostname check)
#   export-receiver.p12    the webhook receiver's key and certificate (DNS:export-receiver), PKCS12, password changeit
#   export-<my>.crt/.key   #220: the MySQL / MariaDB servers' certificates, each with CN and the only subjectAltName its
#                          service name (export-mysql, export-mariadb; the alias export-mysql-alias is NOT in it), and
#                          those of the short smoke servers r32/export.py starts itself (export-mysql97,
#                          export-mariadb1011, export-mariadb118); the keys belong to uid 999 (mysql in both images)
#   truststore.p12         the JDK's default cacerts plus ca.crt: the Java trust store of the Jenkins controller
#                          (javax.net.ssl.trustStore), which the verify modes of a database target and every https
#                          connection of Jenkins use (docs/DESIGN-RECORD-EXPORT.md section 8)
#
# Nothing here is secret beyond the stack: the volume goes with `docker compose down -v`.
set -eu
cd /certs
MY="export-mysql export-mariadb export-mysql97 export-mariadb1011 export-mariadb118"
if [ -s truststore.p12 ] && [ -s export-db.crt ] && [ -s export-receiver.p12 ] && [ -s export-mariadb118.key ]; then
  echo "export-certs: the stack's certificates exist already"
  exit 0
fi
rm -f ./*
openssl req -x509 -newkey rsa:2048 -nodes -sha256 -days 30 -keyout ca.key -out ca.crt \
  -subj "/CN=Batch Control e2e export CA" \
  -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" 2>/dev/null
for n in export-db export-receiver $MY; do
  openssl req -newkey rsa:2048 -nodes -sha256 -keyout "$n.key" -out "$n.csr" -subj "/CN=$n" 2>/dev/null
  printf 'subjectAltName=DNS:%s\nbasicConstraints=CA:FALSE\nkeyUsage=digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\n' "$n" > "$n.ext"
  openssl x509 -req -sha256 -days 30 -in "$n.csr" -CA ca.crt -CAkey ca.key -CAcreateserial -out "$n.crt" -extfile "$n.ext" 2>/dev/null
done
openssl pkcs12 -export -in export-receiver.crt -inkey export-receiver.key -certfile ca.crt -name export-receiver \
  -out export-receiver.p12 -passout pass:changeit
keytool -importkeystore -noprompt -srckeystore "${JAVA_HOME:-/opt/java/openjdk}/lib/security/cacerts" -srcstorepass changeit \
  -destkeystore truststore.p12 -deststoretype PKCS12 -deststorepass changeit >/dev/null 2>&1
keytool -importcert -noprompt -alias batch-control-e2e-export-ca -file ca.crt -keystore truststore.p12 -storetype PKCS12 \
  -storepass changeit >/dev/null
rm -f ca.key ca.srl ./*.csr ./*.ext export-receiver.key
# PostgreSQL (alpine image: user postgres = uid 70) refuses a key file others can read
chown 70:70 export-db.key
chmod 600 export-db.key
# MySQL and MariaDB (both images: user mysql = uid 999) read their key as that user
for n in $MY; do chown 999:999 "$n.key"; chmod 600 "$n.key"; chmod 644 "$n.crt"; done
chmod 644 ca.crt export-db.crt export-receiver.crt export-receiver.p12 truststore.p12
# the boot-time JCasC directory of compose.export.yml: the driver's section O writes a file into it
if [ -d /casc ]; then chown 1000:1000 /casc; fi
echo "export-certs: CA, export-db, export-receiver and the trust store written"
keytool -list -keystore truststore.p12 -storetype PKCS12 -storepass changeit -alias batch-control-e2e-export-ca | head -2
openssl x509 -in export-db.crt -noout -subject -issuer -ext subjectAltName
openssl x509 -in export-mysql.crt -noout -subject -ext subjectAltName
