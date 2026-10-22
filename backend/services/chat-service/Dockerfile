FROM rust:1.99.0-bookworm AS build
WORKDIR /app
COPY Cargo.toml Cargo.lock ./
COPY src ./src
COPY migrations ./migrations
RUN cargo build --release --locked --jobs 2

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates \
    && rm -rf /var/lib/apt/lists/*
COPY --from=build /app/target/release/chat-service /usr/local/bin/chat-service
USER 65532:65532
ENV CHAT_BIND=0.0.0.0:8092
EXPOSE 8092
ENTRYPOINT ["/usr/local/bin/chat-service"]
