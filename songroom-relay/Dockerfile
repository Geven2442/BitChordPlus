FROM golang:1.24-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY *.go *.html ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags "-s -w" -o /relay .

FROM scratch
COPY --from=build /relay /relay
HEALTHCHECK --interval=60s --timeout=6s --start-period=3s --start-interval=1s --retries=3 CMD ["/relay", "check"]
ENTRYPOINT ["/relay"]
