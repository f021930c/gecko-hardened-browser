.PHONY: all test windows linux clean

all: test windows linux

test:
	go test -race -v ./...

windows:
	mkdir -p dist
	GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o dist/gecko-relay-windows-x64.exe ./cmd/gecko-relay

linux:
	mkdir -p dist
	GOOS=linux GOARCH=amd64 CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o dist/gecko-relay-linux-amd64 ./cmd/gecko-relay
	GOOS=linux GOARCH=arm64 CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o dist/gecko-relay-linux-arm64 ./cmd/gecko-relay

clean:
	rm -rf dist
