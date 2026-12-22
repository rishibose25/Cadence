#!/bin/bash
# Stop the Cadence stack

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

COMPOSE_CMD="docker-compose"
if ! command -v docker-compose &> /dev/null; then
    COMPOSE_CMD="docker compose"
fi

echo "Stopping Cadence stack..."
$COMPOSE_CMD down

echo "Stack stopped."
echo ""
echo "To remove all data (volumes), run:"
echo "  $COMPOSE_CMD down -v"