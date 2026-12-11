# ADR-0030: A lost connection suspends its context for 10 seconds by default

- Status: Accepted
- Date: 2026-12-11

## Context

`reconnectionTimeoutMs` is 0 by default: a WebSocket lost for any reason destroys its `UIContext`, and the terminal
reloads the page. A Wi-Fi roam or a VPN renegotiation of two seconds costs the user the screen: the open popups, the
scroll position, the text being typed, and the time the application takes to build it all again.

The mechanism that avoids it exists and is tested (`docs/guide/reconnection.md`); an application has to ask for it:

- the context is suspended, its writes recorded, compacted and replayed on the new socket: the page shows the current
  state, not the state at the cut;
- the record is bounded (`maxRecordingEntries`, 10,000): beyond it the context is destroyed;
- a page that is gone is not kept: closed, reloaded or navigated away, it is destroyed at once (ADR-0005, ADR-0007);
- a dead connection is noticed by ping and pong (ADR-0006), so the window starts when the cut is seen.

The default was 0 because a trading screen must not resume silently. What is replayed is current, and the terminal
shows the cut (`showReconnectionInformation`, its banner) and tells the page it is back (`onPonyReconnected`): the
resume is not silent.

## Decision

1. `ApplicationConfiguration.reconnectionTimeoutMs` is 10,000 by default. 0 still disables it.
2. The Spring Boot starter follows: `ponysdk.reconnection-timeout` unset gives the default, `0` disables.
3. Nothing else changes: the bootstrap page carries the `pony-reconnection` meta when the window is above 0, as before.

## Options considered

- **Keep 0.** No behaviour changes, and every application that does not read the guide reloads on each network blip.
- **30 seconds or more.** Covers a laptop that sleeps a moment, and keeps for that long the contexts of browsers that
  crashed or lost their network for good, with their feeds running. 10 seconds covers a roam or a renegotiation; an
  application that wants more sets it.
- **On by default, with a flag to make the destroy listeners run at the cut.** Two meanings for "destroyed". The
  `ReconnectionListener` already runs at the cut.

## Consequences

- **A context is destroyed up to 10 seconds after its connection is lost**, not at once. An application that withdraws
  quotes, cancels orders or frees a licence in a `ContextDestroyListener` does it 10 seconds later, or not at all when
  the terminal comes back. To act at the cut, it sets a `ReconnectionListener`, called when the socket is lost; to keep
  the 2.x and early 3.0 behaviour, it sets `reconnectionTimeoutMs` to 0.
- During the window the page shows the last state under the reconnection banner; what the user does in it is not
  sent.
- A custom page that loads the terminal itself sets `window.ponyReconnectMode = true` (or carries the meta), or its
  terminal reloads the page when it reconnects (`docs/guide/reconnection.md`).
- Memory: a suspended context keeps what it held, plus its record, 10,000 entries at most (about 320 KB), for 10
  seconds at most. Pages closed or left are not concerned.
- Depends on the HTTP session outliving a container's inactivity timeout: a reconnection finds its context through
  the session of its cookie (`HttpSessionExpiryTest`).
- `UPGRADING.md` says it. Tests that count on a destroy at the close set the window to 0.
