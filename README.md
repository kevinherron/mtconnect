# MTConnect

Use the Java 17 client to read machine data from an MTConnect agent over HTTP(S).
Try the [Java example](docs/client.md) with the included Python mill.

| Goal | Start here |
| --- | --- |
| Query an agent or follow a stream from Java | [Java client](docs/client.md) · No runtime dependencies |

## Compatibility

The client preserves namespace-qualified vendor data. [Parser tests](docs/client.md#native-specification-coverage)
exercise common XML structures from MTConnect 1.0 through 2.8.

## Build and test

From the repository root, review [.mise.toml](.mise.toml), then run
`mise trust` and `mise install` once to install the pinned JDK and Maven.

```sh
mise exec -- mvn -B -ntp clean verify
```

To install just the Java library and its parent POM in your local Maven
repository, run `mise exec -- mvn -pl mtconnect-client -am clean install`.
The library coordinates are `com.kevinherron.mtconnect:mtconnect-client:1.0-SNAPSHOT`.

## Contributing

Format Java with `mise exec -- mvn spotless:apply`.

## License

This project's code is licensed under the [MIT License](LICENSE).
See [NOTICE](NOTICE) for the source of the XML fixtures.
