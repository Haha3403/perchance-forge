FROM node:22-alpine
WORKDIR /relay
COPY relay.mjs ./
EXPOSE 8787
# Set BRIDGE_PASS in your host's env before exposing this publicly (Render/Railway/Fly/VPS).
CMD ["node", "relay.mjs"]
