.PHONY: all windows test clean

all: test windows

test:
	go test -v ./...

windows:
	mkdir -p dist
	GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o dist/gecko-relay.exe ./cmd/gecko-relay

clean:
	rm -rf dist
