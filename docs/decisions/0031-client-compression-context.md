# ADR-0031: The server asks a page not to keep its compression context between messages

- Status: Accepted
- Date: 2026-12-11

## Context

permessage-deflate is on by default (`wsPermessageDeflateEnabled`, zlib level 3). Measured on 2026-12-11 with the
load of `bench/master-comparison` (500 connections, a 200-cell screen each, 130 changes every 100 ms; JDK 25.0.3,
Jetty 12.1.15, macOS, native allocations read with `vmmap`):

| | Native memory allocated | Live heap | Server to client, per connection |
|---|---|---|---|
| Compression on | 193 to 194 MB | 35 MB | 2.1 KB/s |
| Compression off | 44 to 45 MB | 36 MB | 5 to 7 times more |

Compression costs about 298 KB of native memory per open connection, four times the heap of the screen, outside
`-Xmx` and absent from a heap dump; an idle connection costs the same. Turning it off is not an answer.

With what a browser offers (`permessage-deflate; client_max_window_bits`), each side keeps its compression context
from one message to the next, and Jetty holds one `Deflater` and one `Inflater` per connection until it closes
(`PerMessageDeflateExtension`). Negotiated without context takeover, it returns them to its pool at the end of each
message.

The two directions do not weigh the same:

- server to client is the screen and its updates. Without its context, the same load takes 3.8 KB/s per connection
  instead of 2.1 (+76 %) and frees 255 KB per connection;
- client to server is clicks, values typed and heartbeats: 5 bytes per second per connection in this load.

## Decision

1. When a client offers permessage-deflate and compression is enabled, the server adds `client_no_context_takeover`
   to its response (`WebSocketServlet.createWebsocket`). The rest of what Jetty negotiates is kept.
2. The server keeps its own context: what it sends is compressed as before.
3. No setting. `wsPermessageDeflateEnabled = false` still turns compression off.
4. The driver (`com.ponysdk.driver`) resets its deflater after each message when the response carries the parameter:
   Tyrus reads no parameter of the response.

## Options considered

- **`server_no_context_takeover` as well.** Frees the other 255 KB and costs 76 % of bandwidth on a ticking screen:
  rejected, the stream to the page stays compressed with its history.
- **Releasing the deflater of a connection that has been silent for a while.** Legal without negotiation and free
  while the page is silent, but the first message after it is compressed without history, and it needs Jetty's
  internal extension. Not done.
- **A setting for the parameter.** Nothing to choose: the client to server traffic is too small for its context to
  matter.

## Consequences

- Measured on the same load: 173 to 176 MB of native memory instead of 193 to 194, about 38 KB less per connection
  (13 % of what compression costs). Server to client is unchanged (2.1 KB/s per connection); client to server goes from
  5 to 7 bytes per second per connection.
- RFC 7692 (7.1.1.2) has every client support `client_no_context_takeover` in a response, offered or not. Chromium
  and WebKit do (Playwright 1.65.1: the forms, client commands and smoke tests of the showcase, 36 tests). A client
  that ignores it keeps compressing against a history the server has dropped: its second message cannot be inflated
  and the connection fails. The driver did, before decision 4.
- A client other than a browser or the driver that compresses and ignores the parameter must be fixed, or connect to
  a server with compression off.
