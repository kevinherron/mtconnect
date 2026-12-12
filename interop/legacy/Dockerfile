# The 1.3.0.17 release has no Linux binary. Build the upstream sources with
# GNU C++11, including the version header normally made by CMake.
FROM buildpack-deps:bookworm@sha256:a6dc188ea7bceef80df11e8a750580c5cc9f4a9a05fa343365b26d8b48109eb3 AS build

WORKDIR /src
ADD --checksum=sha256:55e57f7fc009bda5da80e539f9f62fe52523b6eec4898af55422db77ca6f978a \
    https://codeload.github.com/mtconnect/cppagent/tar.gz/5f309419ad173530c0dc543e474ed8d5e363f547 agent.tar.gz
RUN tar xzf agent.tar.gz --strip-components=1
WORKDIR /src/agent
RUN sed -e 's/@AGENT_VERSION_MAJOR@/1/' -e 's/@AGENT_VERSION_MINOR@/3/' \
        -e 's/@AGENT_VERSION_PATCH@/0/' -e 's/@AGENT_VERSION_BUILD@/17/' \
        -e 's/@AGENT_VERSION_RC@//' version.h.in >version.h && \
    printf '%s\n' *.cpp | xargs -P4 -n1 g++ -std=gnu++11 -DDLIB_NO_GUI_SUPPORT -I../lib -I/usr/include/libxml2 -c && \
    g++ -s -o /usr/local/bin/agent *.o -lxml2 -pthread

# Keep only the agent, its shared libraries, and its license in the runtime.
RUN mkdir /runtime && ldd /usr/local/bin/agent | awk '/=> \// {print $3}' | xargs cp --parents -L -t /runtime

FROM debian:bookworm-slim@sha256:e67eeead736ff7bbe258ef088bff683635c561b1fcfefad0806c1df4ab49ce0e
COPY --from=build /runtime/lib/ /usr/lib/
COPY --from=build /usr/local/bin/agent /usr/local/bin/
COPY --from=build /src/LICENSE.TXT /usr/share/doc/cppagent/
WORKDIR /tmp
USER 65534:65534
CMD ["agent", "run", "agent.cfg"]
