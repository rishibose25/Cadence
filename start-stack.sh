#!/bin/bash
# Start the full Cadence stack for integration testing

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

echo "========================================"
echo "Starting Cadence Stack for Integration Tests"
echo "========================================"

# Check for docker-compose
if ! command -v docker-compose &> /dev/null && ! docker compose version &> /dev/null; then
    echo "ERROR: docker-compose not found. Please install Docker Compose."
    exit 1
fi

COMPOSE_CMD="docker-compose"
if ! command -v docker-compose &> /dev/null; then
    COMPOSE_CMD="docker compose"
fi

# Generate certs if not present
if [ ! -f "certs/cert.pem" ] || [ ! -f "certs/key.pem" ]; then
    echo "Generating SSL certificates..."
    ./generate-certs.sh
fi

# Create secrets directory for optional cookies
mkdir -p secrets

# Build and start services
echo "Building and starting services..."
$COMPOSE_CMD build --no-cache backend
$COMPOSE_CMD up -d

# Wait for backend to be healthy
echo "Waiting for backend health check..."
for i in {1..30}; do
    if curl -sf http://localhost:8000/health > /dev/null 2>&1; then
        echo "Backend is healthy!"
        break
    fi
    if [ $i -eq 30 ]; then
        echo "ERROR: Backend health check timed out"
        $COMPOSE_CMD logs backend
        exit 1
    fi
    sleep 2
done

# Wait for nginx to be ready
echo "Waiting for nginx..."
for i in {1..15}; do
    if curl -kf https://localhost/health > /dev/null 2>&1; then
        echo "Nginx is ready!"
        break
    fi
    if [ $i -eq 15 ]; then
        echo "ERROR: Nginx health check timed out"
        $COMPOSE_CMD logs nginx
        exit 1
    fi
    sleep 2
done

echo ""
echo "========================================"
echo "Stack is ready!"
echo "========================================"
echo "Backend API:  http://localhost:8000 (HTTP)"
echo "Backend API:  https://localhost (HTTPS via nginx)"
echo "Health check: https://localhost/health"
echo ""
echo "Run integration tests with:"
echo "  BACKEND_URL=https://localhost pytest backend-python/tests/test_integration_e2e.py -v"
echo ""
echo "View logs with:"
echo "  $COMPOSE_CMD logs -f"
echo ""
echo "Stop stack with:"
echo "  $COMPOSE_CMD down"
echo "========================================"