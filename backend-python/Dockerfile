# Cadence Backend - yt-dlp + FastAPI
# Multi-stage build: builder -> runtime

# ---- Builder stage ----
FROM python:3.13-slim AS builder

# Install system dependencies for building
RUN apt-get update && apt-get install -y --no-install-recommends \
    build-essential \
    curl \
    git \
    && rm -rf /var/lib/apt/lists/*

# Install deno (recommended JS runtime for yt-dlp)
# deno is required for full YouTube support (player_client tv_samsung, PO token)
ENV DENO_VERSION=2.1.4
RUN curl -fsSL "https://github.com/denoland/deno/releases/download/v${DENO_VERSION}/deno-x86_64-unknown-linux-gnu.zip" \
    -o /tmp/deno.zip && \
    unzip /tmp/deno.zip -d /usr/local/bin && \
    rm /tmp/deno.zip && \
    chmod +x /usr/local/bin/deno

# Verify deno
RUN deno --version

# Set working directory
WORKDIR /app

# Copy dependency files
COPY pyproject.toml ./

# Install Python dependencies (including yt-dlp pinned version)
# --break-system-packages needed in container since we're root
RUN pip install --no-cache-dir --break-system-packages \
    -e ".[dev,ytdlp]" \
    "yt-dlp==2026.12.6"

# ---- Runtime stage ----
FROM python:3.13-slim AS runtime

# Install runtime dependencies
RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates \
    ffmpeg \
    libsqlite3-0 \
    && rm -rf /var/lib/apt/lists/*

# Copy deno from builder
COPY --from=builder /usr/local/bin/deno /usr/local/bin/deno

# Copy Python packages from builder
COPY --from=builder /usr/local/lib/python3.13 /usr/local/lib/python3.13
COPY --from=builder /usr/local/bin /usr/local/bin

# Create non-root user
RUN groupadd -r cadence && useradd -r -g cadence cadence

# Set working directory
WORKDIR /app

# Copy application code
COPY --chown=cadence:cadence app/ ./app/

# Create directories for caches
RUN mkdir -p /app/cache/audio && chown -R cadence:cadence /app/cache

# Switch to non-root user
USER cadence

# Environment variables (can be overridden at runtime)
ENV CADENCE_YTDLP_ENABLED=true \
    CADENCE_YTDLP_VERSION_EXPECTED=2026.12.6 \
    CADENCE_YTDLP_WORKERS=2 \
    CADENCE_YTDLP_REQUEST_TIMEOUT_S=15.0 \
    CADENCE_YTDLP_SOCKET_TIMEOUT_S=10.0 \
    CADENCE_YTDLP_JS_RUNTIME=deno \
    CADENCE_YTDLP_PLAYER_CLIENTS=tv_samsung,visionos \
    CADENCE_YTDLP_RESOLVED_TTL_S=18000 \
    CADENCE_YTDLP_CACHE_MARGIN_S=300 \
    CADENCE_YTDLP_SEARCH_TTL_S=180 \
    CADENCE_YTDLP_AUDIO_CACHE_DIR=/app/cache/audio \
    CADENCE_YTDLP_AUDIO_CACHE_MAX_BYTES=0 \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1

# Health check
HEALTHCHECK --interval=30s --timeout=10s --start-period=10s --retries=3 \
    CMD python -c "import httpx; httpx.get('http://localhost:8000/health', timeout=5.0).raise_for_status()" || exit 1

# Expose port
EXPOSE 8000

# Run the application
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000"]