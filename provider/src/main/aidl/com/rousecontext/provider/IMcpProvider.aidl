// The Rouse Context third-party MCP provider contract, protocol version 1.
// See docs/design/third-party-providers.md and issue #843.
//
// STABILITY: this interface is a published, cross-app contract. Binder
// transaction codes are assigned by declaration ORDER, so:
//   - never reorder, rename the parameters of, or remove an existing method;
//   - only ever APPEND new methods, and gate their use on protocolVersion().
package com.rousecontext.provider;

interface IMcpProvider {
    /**
     * The provider protocol version this service speaks
     * (McpProviderContract.PROTOCOL_VERSION for the library that built it).
     * Rouse checks it before connect() and refuses versions outside its
     * supported range.
     */
    int protocolVersion();

    /**
     * Hands the provider one end of a ParcelFileDescriptor.createSocketPair().
     *
     * One MCP session then runs over that socket using the MCP stdio framing:
     * newline-delimited UTF-8 JSON-RPC, one message per line. Rouse is the MCP
     * client; the provider is the MCP server. The session ends when either
     * side closes its end (EOF). Each call starts an independent session.
     *
     * Returns once the session is started, not when it ends. Throws
     * SecurityException if the caller is not Rouse Context.
     */
    void connect(in ParcelFileDescriptor socket);
}
