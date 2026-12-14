#!/bin/bash
# Generate self-signed SSL certificates for local development

set -e

CERTS_DIR="$(dirname "$0")/certs"
mkdir -p "$CERTS_DIR"

# Generate private key
openssl genrsa -out "$CERTS_DIR/key.pem" 4096

# Generate self-signed certificate
openssl req -x509 -new -nodes -key "$CERTS_DIR/key.pem" -sha256 -days 365 \
    -out "$CERTS_DIR/cert.pem" \
    -subj "/C=US/ST=CA/L=San Francisco/O=Cadence/OU=Development/CN=localhost" \
    -addext "subjectAltName=DNS:localhost,IP:127.0.0.1,IP:::1"

# Set proper permissions
chmod 644 "$CERTS_DIR/cert.pem"
chmod 600 "$CERTS_DIR/key.pem"

echo "Certificates generated in $CERTS_DIR/"
echo "  cert.pem: $(ls -lh "$CERTS_DIR/cert.pem" | awk '{print $5}')"
echo "  key.pem:  $(ls -lh "$CERTS_DIR/key.pem" | awk '{print $5}')"

# Show certificate details
openssl x509 -in "$CERTS_DIR/cert.pem" -text -noout | grep -E "Subject:|Issuer:|Not Before:|Not After :|Subject Alternative Name|DNS:|IP Address:"