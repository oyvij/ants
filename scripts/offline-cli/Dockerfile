FROM node:26-bookworm-slim
RUN apt-get update \
    && apt-get install --yes --no-install-recommends python3 strace \
    && rm -rf /var/lib/apt/lists/*
RUN npm install --global @anthropic-ai/claude-code@2.1.358 @openai/codex@0.180.0
USER node
