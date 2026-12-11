# Deployment

A PonySDK server holds each screen in its JVM and talks to its page over one WebSocket that stays open. Whatever
runs in front of it carries long connections to the same JVM; what stops it lets it move its pages first. This page
says what fits, on AWS for the examples, and what to set. Why the drain is built so:
[ADR-0017](../decisions/0017-drain.md).

## What fits, what does not

| Fits | Does not |
|---|---|
| A load balancer that forwards WebSockets: AWS ALB or NLB, nginx, HAProxy, Envoy | A gateway that ends the WebSocket and calls a backend per message: API Gateway WebSocket APIs (they also cut a connection after 2 h, and after 10 min idle) |
| Long-running JVMs: ECS on Fargate or EC2, EC2 Auto Scaling, Kubernetes | Functions: Lambda, any platform that freezes or recycles the process between requests |
| TLS ended at the load balancer, a CDN in front for the static files (CloudFront forwards WebSockets) | |

Nothing else is needed: the state is in the JVM, no shared cache or database for the screens.

## A small deployment on AWS

Two tasks of the application behind an Application Load Balancer, in two availability zones: ECS on Fargate (Fargate
Spot for the lowest price), or two small EC2 instances (Graviton). The order of magnitude is a few tens of dollars a
month for the balancer and two small tasks; the AWS Pricing Calculator gives it for a region and a size.

| Setting | Value | Why |
|---|---|---|
| Target group stickiness | On (load-balancer cookie) | A page that lost its connection reconnects to the server that holds its context ([reconnection](reconnection.md)) |
| Health check path | `/<applicationContextName>/health` | 200 `UP` once the server is up, 503 `DRAINING` while it moves its pages; no session, not cached, unlike the bootstrap page the server builds for each request |
| ALB idle timeout | The default, 60 s | A silent client is pinged every half heartbeat period, 2.5 s by default ([ADR-0006](../decisions/0006-liveness-by-ping.md)): the connection is never idle that long |
| `PonySDKServer.setUseSSL(false)` | | TLS ends at the balancer |
| `setSessionCookieSecure(true)` | The default | The browser speaks HTTPS to the balancer |
| `ApplicationConfiguration.setReconnectionTimeoutMs` | The default, 10 000, or more | A network cut resumes the same context instead of a new page |
| `PonySDKServer.setDrainMillis` | Below the deregistration delay and the stop timeout | See below |

## A server that stops

A deployment, a scale-in or a spot interruption stops a server: the platform takes it out of the target group, sends
SIGTERM, and kills it after its stop timeout. Without a drain, its pages find it gone and reload, all at once.

```java
server.setDrainMillis(25_000);
```

With Spring, the property of the server bean:

```xml
<bean name="ponySDKServer" class="com.ponysdk.impl.main.PonySDKServer" init-method="start">
    <property name="drainMillis" value="25000" />
</bean>
```

In a Spring Boot application the drain runs on Boot's graceful shutdown, from `ponysdk.drain-timeout`
([Spring Boot](spring-boot.md)).

On SIGTERM the server destroys its contexts one by one over four fifths of that time: each page is told, reloads at
its address, and the balancer, which no longer sends anything to a server it drains, sends it to another one. Then
the server stops. Set it below both:

- the target group's deregistration delay (300 s by default; 30 s is plenty with a drain of 25 s);
- the platform's stop timeout: an ECS task's `stopTimeout` (30 s by default, 120 s at most on Fargate), a
  Kubernetes pod's `terminationGracePeriodSeconds`, the two minutes of a spot interruption.

Meanwhile `/health` answers 503: a balancer that only follows health checks (an EC2 Auto Scaling group behind an
ALB, a proxy without a deregistration step) stops sending pages to the server too.

On one server alone the reloaded pages come back to it until it stops: a drain needs a second server.

### Try it on one machine

`./gradlew :sample:runTwoServers` starts two showcase servers, on 8091 and 8093, behind a load balancer on
[http://localhost:8090/sample/](http://localhost:8090/sample/) (`sample/scripts/two-servers.mjs`). It behaves as an
ALB: a cookie keeps a browser on its server, a server leaves the balancer before it is stopped or when its health
check is not 200, and a page whose server left goes to the other one.

```sh
curl localhost:8090/lb                  # the servers, their state, their WebSocket connections
curl -X POST localhost:8090/lb/stop/a   # a leaves the balancer, then gets SIGTERM: its pages reload on b
curl -X POST localhost:8090/lb/start/a  # a starts again and takes new pages once its health check is UP
```

The showcase drains over 5 s: three pages open on a server move one by one, about 1.3 s apart, each at its address.
`sample/tests/drain.spec.js` checks it (`npx playwright test drain`, from `sample/`, with the two servers running).
A single showcase takes another port with `./gradlew :sample:runShowcase -Pport=8091`; its embedding portal takes the
next one.

## What a moved page keeps

A move is a page reload on another server: what the page's address and the browser keep survives, what the screen
held in the JVM does not.

| Kept | Not kept |
|---|---|
| The history token (`uiContext.getHistory().newItem(token, false)`): a selection, a tab, a filter of this tab | What a user typed and did not send |
| Cookies: preferences of the browser, written with `uiContext.getCookies().setCookie`, read at the start from `uiContext.getRequestCookies()` (those of the WebSocket handshake) | The objects of the screen, its subscriptions |
| What the application declares for a move, when the transfer is on (below) | What it does not declare |

The Reconnection page of the showcase shows it: click a price in its frame, type a note, then Move server; the new
session restores the price from its address and the note from the state the move carried. The same page links to
the showcase's own health check.

### Carrying the screen's state

What the address cannot hold (a draft, rows selected, a filter not in the URL) the application can declare for a move
([ADR-0018](../decisions/0018-state-transfer.md)). The page carries it to the next server: no shared store, nothing
written while the screen lives.

```java
// every server of the application: one key of 32 bytes, from the secret store
configuration.setStateTransferKey(Base64.getDecoder().decode(System.getenv("PONYSDK_STATE_KEY")));

// in the entry point
final PTextBox draft = Element.newPTextBox(uiContext.getMovedState().getString("draft", ""));
uiContext.onMove(state -> state.putString("draft", draft.getText()));
```

- `onMove` runs on the context's thread when a drain or `SessionAdmin.move(id)` moves it;
  `SessionAdmin.destroy(id)` carries nothing. It adds a listener and returns its registration: several parts of a
  screen declare their own.
- A form carries its fields with one call: `binder.carry("order")`, once its fields are bound and its bean read
  ([forms](forms.md#a-move-to-another-server)).
- The values are the protocol's types: boolean, int, long, double, string, bytes. Sealed, they must stay under 4 KB
  (they travel in the handshake's URL); a larger state is not carried and logged at WARN.
- The state is sealed with AES-256-GCM under the key and the application's id: the browser can neither read nor
  change it. It opens for two minutes after the move; an altered or late state is refused (WARN) and the page starts
  as after a reload.
- The browser keeps it in the tab's `sessionStorage`, under the page's address, until the next handshake takes it.

A server that crashes has no time to drain: its pages reconnect, the balancer sends them to another server, which
does not know their context, and they reload as after a move.
