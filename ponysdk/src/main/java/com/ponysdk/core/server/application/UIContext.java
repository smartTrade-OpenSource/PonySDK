/*
 * Copyright (c) 2011 PonySDK
 *  Owners:
 *  Luciano Broussal  <luciano.broussal AT gmail.com>
 *  Mathieu Barbier   <mathieu.barbier AT gmail.com>
 *  Nicolas Ciaravola <nicolas.ciaravola.pro AT gmail.com>
 *
 *  WebSite:
 *  http://code.google.com/p/pony-sdk/
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */

package com.ponysdk.core.server.application;

import com.ponysdk.core.server.metrics.PonySDKMetrics;
import com.ponysdk.core.model.ClientToServerModel;
import com.ponysdk.core.model.HandlerModel;
import com.ponysdk.core.model.ServerToClientModel;
import com.ponysdk.core.server.AlreadyDestroyedApplication;
import com.ponysdk.core.server.context.PObjectCache;
import com.ponysdk.core.server.stm.Txn;
import com.ponysdk.core.server.stm.TxnContext;
import com.ponysdk.core.server.websocket.RecordingEncoder;
import com.ponysdk.core.server.websocket.Subprotocols;
import com.ponysdk.core.server.websocket.WebSocket;
import org.eclipse.jetty.websocket.api.StatusCode;
import com.ponysdk.core.ui.basic.PCookies;
import com.ponysdk.core.ui.basic.PHistory;
import com.ponysdk.core.ui.basic.PObject;
import com.ponysdk.core.ui.basic.PWindow;
import com.ponysdk.core.ui.eventbus.*;
import com.ponysdk.core.ui.i18n.Locales;
import com.ponysdk.core.ui.statistic.TerminalDataReceiver;
import com.ponysdk.core.useragent.UserAgent;
import com.ponysdk.core.writer.ModelWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.json.JsonNumber;
import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;
import jakarta.json.JsonValue.ValueType;
import jakarta.json.spi.JsonProvider;
import jakarta.servlet.http.HttpSession;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <p>
 * Provides a way to identify a user across more than one page request or visit to a Web site and to
 * store information about that user.
 * </p>
 * <p>
 * There is ONE unique UIContext for each screen displayed. Each UIContext is bound to the current
 * {@link Application} .
 * </p>
 */
public class UIContext {

    private static final int INITIAL_STREAM_MAP_CAPACITY = 2;
    /** How long an embedded context waits for its terminal's cookie request before a locale change reloads it. */
    private static final long EMBEDDED_COOKIE_GRACE_MS = 500;

    private static final Logger log = LoggerFactory.getLogger(UIContext.class);
    private static final ThreadLocal<UIContext> currentContext = new ThreadLocal<>();
    private static final AtomicInteger uiContextCount = new AtomicInteger();
    /** Shared JsonProvider instance: Parsson, a dependency of PonySDK, is thread-safe, no need to create one per session. */
    private static final JsonProvider SHARED_JSON_PROVIDER = new org.eclipse.parsson.JsonProviderImpl();

    // Cached JSON keys to avoid repeated toStringValue() calls
    private static final String KEY_TYPE_HISTORY = ClientToServerModel.TYPE_HISTORY.toStringValue();
    private static final String KEY_OBJECT_ID = ClientToServerModel.OBJECT_ID.toStringValue();
    private static final String KEY_PARENT_OBJECT_ID = ClientToServerModel.PARENT_OBJECT_ID.toStringValue();

    private final int ID;

    private final ReentrantLock lock = new ReentrantLock();
    private Map<String, Object> attributes;

    private final PObjectCache pObjectCache = new PObjectCache();
    private int objectCounter = 1;

    private Map<Integer, StreamHandler> streamListenerByID;
    private int streamRequestCounter = 0;

    private final PHistory history = new PHistory();
    private final com.ponysdk.core.ui.eventbus.EventBus rootEventBus = new com.ponysdk.core.ui.eventbus.EventBus();

    /** Its cookie requests go through this context's private stackCookieRequest: no public door on UIContext. */
    private final PCookies cookies = new PCookies(this::stackCookieRequest);

    private Set<ContextDestroyListener> destroyListeners;
    private final TxnContext context;
    private final Set<DataListener> listeners = new CopyOnWriteArraySet<>();

    private TerminalDataReceiver terminalDataReceiver;

    private boolean alive = true;
    private volatile boolean suspended = false;  // volatile: read by timeout thread + resume
    private volatile int suspension; // generation of the current suspension: a timer ends only its own
    private volatile long suspendedAt; // read by SessionAdmin
    private volatile long suspensionTimeoutMs;
    private volatile boolean reconnectionHeld; // set by SessionAdmin, read by the reconnection path
    private int closeStatusCode = StatusCode.NO_CODE;

    /** Records all protocol operations during suspension for replay on reconnection (volatile: read by SessionAdmin). */
    private volatile RecordingEncoder recordingEncoder;

    private Latency roundtripLatency;
    private Latency networkLatency;
    private Latency terminalLatency;

    private final ApplicationConfiguration configuration;
    private volatile WebSocket socket; // replaced on resume, read by SessionAdmin

    private final AtomicLong lastReceivedTime = new AtomicLong(System.currentTimeMillis());
    private final AtomicLong lastSentTime = new AtomicLong(System.currentTimeMillis());

    private final ModelWriter modelWriter;

    // Snapshot of the upgrade-request data, captured during the handshake (see
    // WebSocketServlet#createWebsocket) BEFORE Jetty 12 recycles the underlying servlet request.
    // Reading the live JettyServerUpgradeRequest lazily post-upgrade throws NPE / returns stale data,
    // so parameter map, User-Agent and session are all served from this immutable snapshot.
    private final com.ponysdk.core.server.websocket.UpgradeRequestData upgradeRequestData;

    /**
     * The keys of an embedded terminal's context, null for a page's. Its handshake carries the host's attributes and
     * offers "ponysdk": a page's link can carry the attributes, not the subprotocol.
     */
    private final ContextKeys keys;
    /** What the page carried from the server it moved from (ADR-0018). */
    private final MovedState movedState;
    private final List<java.util.function.Consumer<MovedState>> moveListeners = new CopyOnWriteArrayList<>();

    private final StringDictionary stringDictionary;

    /** What the visitor reads and writes in: negotiated at the handshake, changed by {@link #setLocale(Locale)}. */
    private volatile Locale locale;

    /** Optional OTel metrics — null if not configured. */
    private PonySDKMetrics metrics;

    /** Upgrade data taken from the socket ({@link WebSocket#getUpgradeRequestData()}), no shared dictionary. */
    public UIContext(final WebSocket socket, final TxnContext context, final ApplicationConfiguration configuration) {
        this(socket, context, configuration, socket != null ? socket.getUpgradeRequestData() : null, null);
    }

    public UIContext(final WebSocket socket, final TxnContext context, final ApplicationConfiguration configuration,
                     final com.ponysdk.core.server.websocket.UpgradeRequestData upgradeRequestData) {
        this(socket, context, configuration, upgradeRequestData, null);
    }

    public UIContext(final WebSocket socket, final TxnContext context, final ApplicationConfiguration configuration,
                     final com.ponysdk.core.server.websocket.UpgradeRequestData upgradeRequestData,
                     final SharedDictionaryProvider sharedDictionaryProvider) {
        this.ID = uiContextCount.incrementAndGet();
        this.socket = socket;
        this.configuration = configuration;
        this.context = context;
        if (context.getWriter() != null) {
            context.getWriter().bindTo(this);
            context.getWriter().setCoalescing(configuration.isUpdateCoalescingEnabled());
        }
        this.modelWriter = context.getWriter();
        if (upgradeRequestData == null) {
            log.warn("No upgrade request data for UIContext #{}: parameters, headers and cookies read as empty,"
                    + " session, host and remote address as null", ID);
            this.upgradeRequestData = new com.ponysdk.core.server.websocket.UpgradeRequestData(null, null, null);
        } else {
            this.upgradeRequestData = upgradeRequestData;
        }
        this.keys = this.upgradeRequestData.getParameterMap().containsKey(ClientToServerModel.HOST_ATTRIBUTES.toStringValue())
                && Subprotocols.offered(this.upgradeRequestData.getHeader(Subprotocols.HEADER)) ? ContextKeys.create() : null;
        this.movedState = openMovedState();

        this.locale = negotiatedLocale(configuration.getSupportedLocales());

        // Initialize StringDictionary based on configuration
        if (configuration.isStringDictionaryEnabled()) {
            this.stringDictionary = new StringDictionary(
                configuration.getStringDictionaryMaxSize(),
                configuration.getStringDictionaryMinLength(),
                configuration.getStringDictionaryMaxEvictionsPerFlush()
            );
            this.stringDictionary.setAdmitOnSecondUse(configuration.isStringDictionaryAdmitOnSecondUse());
            this.stringDictionary.setAdaptiveEviction(configuration.isStringDictionaryAdaptiveEviction());
            // Pre-seed from shared provider (learned from previous sessions)
            this.stringDictionary.initFromSharedProvider(sharedDictionaryProvider);
        } else {
            this.stringDictionary = null;
        }
    }

    /** The visitor's choice (cookie), else the best match of Accept-Language, else the first; the JVM's without i18n. */
    private Locale negotiatedLocale(final List<Locale> supported) {
        if (supported.isEmpty()) return Locale.getDefault();
        String cookie = null;
        for (final java.net.HttpCookie c : upgradeRequestData.getCookies()) {
            if (c.getName().equals(Locales.COOKIE)) cookie = c.getValue();
        }
        return Locales.negotiate(supported, cookie, upgradeRequestData.getHeader("Accept-Language"));
    }

    /**
     * The locale of this context: the one the visitor chose, else the best match of the browser's Accept-Language among
     * {@link ApplicationConfiguration#getSupportedLocales()}, else the first of them (docs/decisions/0022-locale.md).
     * The JVM's default locale when the application supports none.
     */
    public Locale getLocale() {
        return locale;
    }

    /**
     * Changes the visitor's locale to the supported locale that fits, keeps the choice in a cookie, and reloads the page
     * at its history token, which comes back in that locale: the context's screens are built again. Nothing happens
     * for the current locale, so that an entry point may call it at each start.
     *
     * @throws IllegalStateException    when the application supports no locale
     * @throws IllegalArgumentException when none of the supported locales fits
     */
    public void setLocale(final Locale locale) {
        final List<Locale> supported = configuration.getSupportedLocales();
        if (supported.isEmpty()) throw new IllegalStateException("No supported locales: ApplicationConfiguration.setSupportedLocales");
        final Locale match = Locales.match(supported, locale.toLanguageTag());
        if (match == null) throw new IllegalArgumentException(locale.toLanguageTag() + " is not one of " + supported);
        if (match.equals(this.locale)) return;
        this.locale = match;
        execute(() -> cookies.setCookie(Locales.COOKIE, match.toLanguageTag(), PCookies.CookieOptions
            .expires(java.time.Instant.now().plus(java.time.Duration.ofDays(365))).withPath("/").sameSite(PCookies.SameSite.LAX)));
        // An embedded page's cookie is set by a request its terminal makes: the context stays for it to find it
        if (isEmbedded()) CompletableFuture.delayedExecutor(EMBEDDED_COOKIE_GRACE_MS, TimeUnit.MILLISECONDS, task -> Thread.ofVirtual().start(task))
            .execute(this::destroyByAdministrator);
        else destroyByAdministrator();
    }

    /**
     * Returns the current UIContext
     *
     * @return The current UIContext
     */
    public static UIContext get() {
        return currentContext.get();
    }

    /**
     * Removed the current UIContext
     */
    public static void remove() {
        currentContext.remove();
    }

    /**
     * Sets the current UIContext
     *
     * @param uiContext the UIContext
     */
    public static void setCurrent(final UIContext uiContext) {
        currentContext.set(uiContext);
    }

    /**
     * Gets the default {@link com.ponysdk.core.ui.eventbus.EventBus}
     *
     * @return the root event bus
     */
    public com.ponysdk.core.ui.eventbus.EventBus getRootEventBus() {
        return rootEventBus;
    }

    /**
     * Gets the ID of the UIContext
     *
     * @return the ID
     */
    public int getID() {
        return ID;
    }

    /**
     * Adds a {@link DataListener} to the UIContext
     *
     * @param listener the data listener
     * @return {@code true} if this set did not already contain the specified element
     */
    public boolean addDataListener(final DataListener listener) {
        return listeners.add(listener);
    }

    /**
     * Removes the {@link DataListener} from UIContext
     *
     * @param listener the data listener
     * @return {@code true} if this set contained the specified element
     */
    public boolean removeDataListener(final DataListener listener) {
        return listeners.remove(listener);
    }

    /**
     * Executes a {@link Runnable} that represents a task in a graphical context
     * This method locks the UIContext
     *
     * @param runnable the tasks
     */
    public boolean execute(final Runnable runnable) {
        if (!isAlive()) return false;
        final UIContext outer = UIContext.get();
        if (outer != this) {
            // Clock reads only when metrics are wired — execute() runs for every client event/push
            final PonySDKMetrics m = metrics;
            final long lockStart = m != null ? System.currentTimeMillis() : 0;
            acquire();
            final long runStart = m != null ? System.currentTimeMillis() : 0;
            if (m != null) m.recordLockWait(runStart - lockStart);
            // Run from inside another context's transaction (e.g. a push from a handler): that one is suspended
            Txn txn = Txn.get();
            final Txn suspended = txn.isActive() ? Txn.replace(txn = new Txn()) : null;
            try {
                txn.begin(context);
                try {
                    runnable.run();
                    txn.commit();
                    if (m != null) m.recordExecute(System.currentTimeMillis() - runStart);
                    return true;
                } catch (final Throwable e) {
                    log.error("Cannot process client instruction for UIContext #{}", ID, e);
                    txn.rollback();
                    if (m != null) m.recordExecute(System.currentTimeMillis() - runStart);
                    return false;
                }
            } finally {
                if (suspended != null) Txn.replace(suspended);
                release();
                if (outer != null) setCurrent(outer);
            }
        } else {
            runnable.run();
            return false;
        }
    }

    /**
     * Stimulates all {@link DataListener} with a list of object
     *
     * @param data list of object
     */
    public boolean pushToClient(final List<Object> data) {
        if (isAlive() && data != null && !listeners.isEmpty()) {
            return execute(() -> {
                try {
                    listeners.forEach(listener -> data.forEach(listener::onData));
                } catch (final Throwable e) {
                    log.error("Cannot send data", e);
                }
            });
        } else {
            return false;
        }
    }


    /**
     * Stimulates all {@link DataListener} with an object
     *
     * @param data the object
     */
    public boolean pushToClient(final Object data) {
        if (isAlive() && data != null && !listeners.isEmpty()) {
            return execute(() -> {
                try {
                    listeners.forEach(listener -> listener.onData(data));
                } catch (final Throwable e) {
                    log.error("Cannot send data", e);
                }
            });
        } else {
            return false;
        }
    }

    /**
     * Sends data to the targeted {@link PObject} from {@link JsonObject} instruction
     * Called from terminal side
     *
     * @param jsonObject the JSON instructions
     */
    public void fireClientData(final JsonObject jsonObject) {
        if (jsonObject.containsKey(KEY_TYPE_HISTORY)) {
            history.fireHistoryChanged(jsonObject.getString(KEY_TYPE_HISTORY));
        } else {
            final JsonValue jsonValue = jsonObject.get(KEY_OBJECT_ID);
            final int objectID = switch (jsonValue.getValueType()) {
                case NUMBER -> ((JsonNumber) jsonValue).intValue();
                case STRING -> Integer.parseInt(((JsonString) jsonValue).getString());
                default -> {
                    log.error("unknown reference from the browser. Unable to execute instruction: {}", jsonObject);
                    yield -1;
                }
            };
            if (objectID == -1) return;

            //Cookies
            if (objectID == 0) {
                cookies.onClientData(jsonObject);
            } else {
                final PObject object = getObject(objectID);

                if (object == null) {
                    // An id already given out is an object the server collected: its TYPE_GC raced this event
                    if (objectID < objectCounter) log.debug("Instruction for collected object #{} dropped: {}", objectID, jsonObject);
                    else log.error("unknown reference from the browser. Unable to execute instruction: {}", jsonObject);

                    if (jsonObject.containsKey(KEY_PARENT_OBJECT_ID)) {
                        final int parentObjectID = jsonObject.getJsonNumber(KEY_PARENT_OBJECT_ID)
                                .intValue();
                        final PObject gcObject = getObject(parentObjectID);
                        if (log.isWarnEnabled()) log.warn(String.valueOf(gcObject));
                    }

                    return;
                }

                if (terminalDataReceiver != null) terminalDataReceiver.onDataReceived(object, jsonObject);

                try {
                    object.onClientData(jsonObject);
                } finally {
                    object.onClientDataProcessed(jsonObject);
                }
            }
        }
    }

    /**
     * Sets a {@link TerminalDataReceiver}
     *
     * @param terminalDataReceiver the terminal data receiver
     */
    public void setTerminalDataReceiver(final TerminalDataReceiver terminalDataReceiver) {
        this.terminalDataReceiver = terminalDataReceiver;
    }

    /**
     * Locks the current UIContext
     */
    /** True if the calling thread holds this context's lock (cheaper than a {@link #get()} ThreadLocal lookup). */
    public boolean isHeldByCurrentThread() {
        return lock.isHeldByCurrentThread();
    }

    public void acquire() {
        lock.lock();
        currentContext.set(this);
    }

    /**
     * Unlock the current UIContext
     */
    public void release() {
        currentContext.set(null); // not remove(): the next acquire() on this thread would allocate a new entry
        lock.unlock();
    }

    /**
     * Generates the new {@link PObject} id
     *
     * @return the new ID
     */
    public int nextID() {
        return objectCounter++;
    }

    /**
     * Registers a {@link PObject} in the UIContext
     *
     * @param pObject the pObject
     * @see #getObject(int)
     */
    public void registerObject(final PObject pObject) {
        pObjectCache.add(pObject);
    }

    /**
     * Gets the {@link PObject} with a specific object ID
     *
     * @param objectID the object ID of the searched {@link PObject}
     * @return the {@link PObject} or null if not found
     * @see #registerObject(PObject)
     */
    public PObject getObject(final int objectID) {
        return pObjectCache.get(objectID);
    }

    /**
     * Registers a {@link StreamHandler} that will be called on the terminal side
     *
     * @param streamListener the stream handler
     */
    public void stackStreamRequest(final StreamHandler streamListener) {
        stackStreamRequest(streamListener, PWindow.getMain());
    }

    /**
     * Registers a {@link StreamHandler} that will be called on the terminal side
     *
     * @param streamListener the stream handler
     * @param window         Window target
     */
    public void stackStreamRequest(final StreamHandler streamListener, final PWindow window) {
        final int streamRequestID = nextStreamRequestID();

        final ModelWriter writer = getWriter();
        writer.beginObject(window);
        writer.write(ServerToClientModel.TYPE_ADD_HANDLER, 0);
        writer.write(ServerToClientModel.HANDLER_TYPE, HandlerModel.HANDLER_STREAM_REQUEST.getValue());
        writer.write(ServerToClientModel.STREAM_REQUEST_ID, streamRequestID);
        writer.endObject();

        if (streamListenerByID == null) streamListenerByID = new HashMap<>(INITIAL_STREAM_MAP_CAPACITY);
        streamListenerByID.put(streamRequestID, streamListener);
    }

    /**
     * Registers a {@link StreamHandler} that will be called on the terminal object of a {@link PObject}
     *
     * @param streamListener the stream handler
     * @param pObject        the {@link PObject}
     */
    public void stackEmbeddedStreamRequest(final StreamHandler streamListener, final PObject pObject) {
        final int streamRequestID = nextStreamRequestID();

        final ModelWriter writer = getWriter();
        writer.beginObject(pObject.getWindow());
        if (pObject.getFrame() != null) writer.write(ServerToClientModel.FRAME_ID, pObject.getFrame().getID());
        writer.write(ServerToClientModel.TYPE_ADD_HANDLER, pObject.getID());
        writer.write(ServerToClientModel.HANDLER_TYPE, HandlerModel.HANDLER_EMBEDDED_STREAM_REQUEST.getValue());
        writer.write(ServerToClientModel.STREAM_REQUEST_ID, streamRequestID);
        writer.endObject();

        if (streamListenerByID == null) streamListenerByID = new HashMap<>(INITIAL_STREAM_MAP_CAPACITY);
        streamListenerByID.put(streamRequestID, streamListener);
    }

    /**
     * Registers a {@link StreamHandler} that the terminal of an embedded application fetches with its credentials
     * from the application's origin, without showing it: what a response sets there, cookies, is the application's
     * (docs/decisions/0009-embedding-limits.md, decision 7).
     *
     * @param streamListener the stream handler
     */
    private void stackCookieRequest(final StreamHandler streamListener) {
        final int streamRequestID = nextStreamRequestID();

        final ModelWriter writer = getWriter();
        writer.beginObject(PWindow.getMain());
        writer.write(ServerToClientModel.TYPE_ADD_HANDLER, 0);
        writer.write(ServerToClientModel.HANDLER_TYPE, HandlerModel.HANDLER_COOKIE_REQUEST.getValue());
        writer.write(ServerToClientModel.STREAM_REQUEST_ID, streamRequestID);
        writer.endObject();

        if (streamListenerByID == null) streamListenerByID = new HashMap<>(INITIAL_STREAM_MAP_CAPACITY);
        streamListenerByID.put(streamRequestID, streamListener);
    }

    /**
     * Generates the new stream id
     *
     * @return the new ID
     */
    private int nextStreamRequestID() {
        return streamRequestCounter++;
    }

    /**
     * Removes the {@link StreamHandler} with a specific ID in the current UIContext
     *
     * @param streamID the stream ID
     * @return the removed stream handler or null if not found
     */
    public StreamHandler removeStreamListener(final int streamID) {
        return streamListenerByID != null ? streamListenerByID.remove(streamID) : null;
    }

    /**
     * Closes the current UIContext
     */
    public void close() {
        close(null);
    }

    /** With the sealed state of a move, which the terminal keeps for its next handshake (ADR-0018). */
    private void close(final String movedStateToken) {
        context.getWriter().drainPendingUpdates(); // a block held back by the writer comes first
        socket.beginObject();
        if (movedStateToken != null) socket.encode(ServerToClientModel.CONTEXT_STATE, movedStateToken);
        socket.encode(ServerToClientModel.DESTROY_CONTEXT, null);
        socket.endObject();
    }

    /**
     * The state the page carried from the server it moved from (ADR-0018), to read before building the screen: empty
     * when it carried none, when it did not open (altered, too old, another key) or when the transfer is off.
     */
    public MovedState getMovedState() {
        return movedState;
    }

    /**
     * What a move of this context to another server carries (a drain, {@link SessionAdmin#move}): each listener fills
     * the state, on the context's thread, as the context moves, in the order they were added; a form's
     * {@code Binder.carry} adds one for its fields. Needs {@link ApplicationConfiguration#setStateTransferKey}.
     */
    public com.ponysdk.core.ui.eventbus.HandlerRegistration onMove(final java.util.function.Consumer<MovedState> listener) {
        moveListeners.add(listener);
        return () -> moveListeners.remove(listener);
    }

    private MovedState openMovedState() {
        final byte[] key = configuration.getStateTransferKey();
        final List<String> carried = upgradeRequestData.getParameterMap().get(ClientToServerModel.MOVED_STATE.toStringValue());
        if (key == null || carried == null) return new MovedState();
        try {
            return new StateSeal(key, configuration.getApplicationID(), java.time.Clock.systemUTC()).open(carried.getFirst());
        } catch (final IllegalArgumentException e) {
            log.warn("UIContext #{}: the state its page carried is refused: {}", ID, e.getMessage());
            return new MovedState();
        }
    }

    private String sealMovedState() {
        final byte[] key = configuration.getStateTransferKey();
        if (key == null || moveListeners.isEmpty()) return null;
        try {
            final MovedState state = new MovedState();
            for (final java.util.function.Consumer<MovedState> listener : moveListeners) listener.accept(state);
            if (state.isEmpty()) return null;
            final String token = new StateSeal(key, configuration.getApplicationID(), java.time.Clock.systemUTC()).seal(state);
            if (token == null) log.warn("UIContext #{}: its moved state, sealed, is over {} characters: not carried", ID,
                StateSeal.MAX_TOKEN_LENGTH);
            return token;
        } catch (final Exception e) { // the application's listener, or the cipher
            log.error("UIContext #{}: its moved state is not carried", ID, e);
            return null;
        }
    }

    /**
     * force flush instructions to the server
     */
    public void flush() {
        if (isAlive()) {
            context.getWriter().drainPendingUpdates();
            socket.flush();
        }
    }

    /**
     * Binds an object to this session, using the name specified. If an object of the same name is already bound to the
     * session, the object is replaced.
     * <p>
     * If the value passed in is null, this has the same effect as calling {@link #removeAttribute(String)}.
     *
     * @param name  the name to which the object is bound; cannot be null
     * @param value the object to be bound
     */
    public void setAttribute(final String name, final Object value) {
        if (value == null) removeAttribute(name);
        else {
            if (attributes == null) attributes = new HashMap<>(4);
            attributes.put(name, value);
        }
    }

    /**
     * Removes the object bound with the specified name from this session. If
     * the session does not have an object bound with the specified name, this
     * method does nothing.
     *
     * @param name the name of the object to remove from this session
     */
    public Object removeAttribute(final String name) {
        return attributes != null ? attributes.remove(name) : null;
    }

    /**
     * Returns the object bound with the specified name in this session, or <code>null</code> if no
     * object is bound under the name.
     *
     * @param name a string specifying the name of the object
     * @return the object with the specified name
     */
    public <T> T getAttribute(final String name) {
        return attributes != null ? (T) attributes.get(name) : null;
    }

    /**
     * Destroys the current UIContext when the {@link com.ponysdk.core.server.websocket.WebSocket} is closed
     * <p>
     * This method locks the UIContext
     */
    /** {@link #onDestroy(int)} without a known close status code. */
    public void onDestroy() {
        onDestroy(StatusCode.NO_CODE);
    }

    public void onDestroy(final int statusCode) {
        //we used to avoid calling socket.close() there, but sometimes jetty does not close the WS
        //when there is an exception in a listener => always call close since it is a no-op on a closed WS
        this.closeStatusCode = statusCode;
        destroy();
    }

    /**
     * Destroys the current UIContext when the {@link Application} is destroyed
     * <p>
     * This method locks the UIContext
     */
    void destroyFromApplication() {
        if (!isAlive()) return;
        acquire();
        try {
            doDestroy();
            socket.close();
        } finally {
            release();
        }
    }

    /**
     * Destroys the UIContext
     * <p>
     * This method locks the UIContext
     */
    public void destroy() {
        if (!isAlive()) return;
        acquire();
        try {
            doDestroy();
            context.deregisterUIContext(ID);
            socket.close();
        } finally {
            release();
        }
    }

    /**
     * Disconnects and destroys the UIContext
     * <p>
     * This method locks the UIContext
     */
    public void disconnect() {
        if (!isAlive()) return;
        acquire();
        try {
            this.closeStatusCode = StatusCode.NORMAL;
            doDestroy();
            context.deregisterUIContext(ID);
            socket.disconnect();
        } finally {
            release();
        }
    }

    /**
     * Destroys effectively the UIContext.
     * <p>
     * Cleanup order:
     * <ol>
     *   <li>Sets {@code alive=false} and {@code suspended=false}</li>
     *   <li>Clears the {@link RecordingEncoder} and resets {@link ModelWriter} to the raw socket</li>
     *   <li>Flushes {@link StringDictionary} frequency data to the shared provider</li>
     *   <li>Fires all {@link ContextDestroyListener}s (set is nulled before iteration)</li>
     * </ol>
     * Must be called under the UIContext lock.
     */
    private void doDestroy() {
        alive = false;
        suspended = false;

        // Clear and release the recording encoder to avoid retaining buffered entries
        final RecordingEncoder rec = recordingEncoder;
        recordingEncoder = null;
        if (rec != null) {
            rec.clear();
            // Reset ModelWriter encoder so it no longer references the recorder
            context.getWriter().setEncoder(socket);
        }

        // Flush string dictionary frequency data to shared provider
        if (stringDictionary != null) {
            stringDictionary.flushToSharedProvider();
        }

        if (destroyListeners != null) {
            final Set<ContextDestroyListener> toNotify = destroyListeners;
            destroyListeners = null;
            for (final ContextDestroyListener listener : toNotify) {
                try {
                    listener.onBeforeDestroy(this);
                } catch (final AlreadyDestroyedApplication e) {
                    if (log.isDebugEnabled()) log.debug("Exception while destroying UIContext #" + getID(), e);
                } catch (final Exception e) {
                    log.error("Exception while destroying UIContext #" + getID(), e);
                }
            }
        }
    }

    /**
     * Adds a {@link ContextDestroyListener} that will be notified when the UIContext is destroyed.
     * No-op if the UIContext is already destroyed.
     *
     * @param listener the context destroy listener
     * @see #destroy()
     */
    public void addContextDestroyListener(final ContextDestroyListener listener) {
        Set<ContextDestroyListener> dl = destroyListeners;
        if (dl == null) {
            if (!alive) return; // already destroyed — ignore silently
            destroyListeners = dl = new HashSet<>(4);
        }
        dl.add(listener);
    }

    /**
     * Removes a {@link ContextDestroyListener}.
     *
     * @param listener the context destroy listener
     * @see #destroy()
     */
    public void removeContextDestroyListener(final ContextDestroyListener listener) {
        final Set<ContextDestroyListener> dl = destroyListeners;
        if (dl != null) dl.remove(listener);
    }

    /**
     * Sends the round trip
     * <p>
     * This method locks the UIContext
     */
    public void sendRoundTrip() {
        acquire();
        try {
            context.getWriter().drainPendingUpdates(); // never inside a block held back by the writer
            socket.sendRoundTrip();
        } catch (final Throwable e) {
            log.error("Cannot send server round trip to UIContext #" + getID(), e);
        } finally {
            release();
        }
    }

    /**
     * Returns the alive state of the current UIContext
     *
     * @return the alive state
     */
    public boolean isAlive() {
        return alive;
    }

    public int getCloseStatusCode() {
        return closeStatusCode;
    }

    /**
     * Gets the {@link ApplicationConfiguration} of the UIContext
     *
     * @return The configuration
     */
    public ApplicationConfiguration getConfiguration() {
        return configuration;
    }

    /**
     * Gets the {@link PHistory} of the UIContext
     *
     * @return the PHistory
     */
    public PHistory getHistory() {
        return history;
    }

    public String getHistoryToken() {
        final List<String> tokens = upgradeRequestData.getParameterMap()
                .get(ClientToServerModel.TYPE_HISTORY.toStringValue());
        return tokens != null && !tokens.isEmpty() ? tokens.get(0) : null;
    }

    /**
     * The query parameters of the WebSocket upgrade request, captured at handshake time (safe to read
     * at any point in the session: Jetty 12 recycles the servlet request after the upgrade).
     *
     * @return the parameter map (never null)
     */
    public Map<String, List<String>> getParameterMap() {
        return upgradeRequestData.getParameterMap();
    }

    /**
     * The keys of an embedded terminal's context (docs/decisions/0009-embedding-limits.md), what proves it to the
     * servlets and to a reconnection without the session cookie.
     *
     * @return the keys, null for a page's context
     */
    public ContextKeys getKeys() {
        return keys;
    }

    /** Whether the terminal runs in a {@code <pony-app>} element of another page (ADR-0008), not in its own page. */
    public boolean isEmbedded() {
        return keys != null;
    }

    /**
     * Gets the {@link PCookies} of the UIContext
     *
     * @return the PCookies
     */
    public PCookies getCookies() {
        return cookies;
    }

    /**
     * Get a cookie from the {@link PCookies} of the UIContext
     *
     * @return the cookie
     */
    public String getCookie(final String name) {
        return getCookies().getCookie(name);
    }

    public void onMessageReceived() {
        lastReceivedTime.set(System.currentTimeMillis());
    }

    /** See {@link WebSocket#ping()}. */
    public void ping() {
        final WebSocket s = socket;
        if (s != null) s.ping();
    }

    /** See {@link WebSocket#connectionDead()}. */
    public void connectionDead() {
        final WebSocket s = socket;
        if (s != null) s.connectionDead();
    }

    public long getLastReceivedTime() {
        return lastReceivedTime.get();
    }

    public void onMessageSent() {
        lastSentTime.set(System.currentTimeMillis());
    }

    public long getLastSentTime() {
        return lastSentTime.get();
    }

    public UserAgent getUserAgent() {
        return UserAgent.parseUserAgentString(upgradeRequestData.getUserAgent());
    }

    public HttpSession getSession() {
        return upgradeRequestData.getSession();
    }

    public <T> T getApplicationAttribute(final String name) {
        return context.getAttribute(name);
    }

    public void setApplicationAttribute(final String name, final Object value) {
        context.setAttribute(name, value);
    }

    public String getApplicationId() {
        return context.getId();
    }

    public void setWebSocketListener(final WebSocket.Listener listener) {
        socket.setListener(listener);
    }

    /**
     * Gets the {@link Application} of the UIContext
     *
     * @return The Application
     */
    public Application getApplication() {
        return context.getApplication();
    }

    public void setMetrics(final PonySDKMetrics metrics) {
        this.metrics = metrics;
    }

    public PonySDKMetrics getMetrics() {
        return metrics;
    }

    /**
     * Suspends this UIContext on WebSocket disconnect, keeping all widget state intact.
     * Called only when transparent reconnection is enabled.
     * <p>
     * During suspension, {@link #execute(Runnable)} still runs runnables (mutating PObject state)
     * but writes go to a {@link RecordingEncoder} — buffered, not sent over the wire.
     * On {@link #resume(WebSocket)}, the buffer is compacted (consecutive updates merged,
     * create+remove cancelled) and replayed on the new WebSocket in a single flush.
     *
     * @param timeoutMs how long to wait for reconnection before destroying (ms)
     */
    public void suspend(final long timeoutMs) {
        if (!alive) return; // no client can come back to a destroyed context
        final int generation = ++suspension; // single writer: the socket's close path
        suspendedAt = System.currentTimeMillis();
        suspensionTimeoutMs = timeoutMs;
        final int maxEntries = configuration.getMaxRecordingEntries();
        recordingEncoder = new RecordingEncoder(maxEntries, (count, max) -> {
            log.warn("UIContext #{} recording buffer overflow ({}/{}) — destroying session to prevent unbounded memory growth",
                    ID, count, max);
            Thread.ofVirtual().start(this::destroy);
        });
        // Swap to RecordingEncoder — all protocol writes are buffered
        context.getWriter().setEncoder(recordingEncoder);
        // Last: a reconnection resumes the context as soon as it reads it suspended (WebSocket#onWebSocketOpen)
        suspended = true;
        log.info("UIContext #{} suspended, waiting for reconnection (timeout={}ms)", ID, timeoutMs);
        CompletableFuture.delayedExecutor(timeoutMs, TimeUnit.MILLISECONDS, task -> Thread.ofVirtual().start(task)).execute(() -> {
            if (suspended && suspension == generation) {
                log.info("UIContext #{} reconnection timeout — destroying", ID); // the policy at work: a client that did not return
                destroy();
            }
        });
    }

    /**
     * Resumes a suspended UIContext with a new WebSocket.
     * Compacts the recorded buffer (merges updates, cancels create+remove pairs),
     * replays it on the new socket, then signals the client with {@code RECONNECT_CONTEXT}.
     */
    public void resume(final WebSocket newSocket) {
        if (!suspended) throw new IllegalStateException("UIContext #" + ID + " is not suspended");
        // Read before alive: doDestroy clears the recorder after it clears alive, so a recorder destroyed meanwhile
        // is seen as a destroyed context here, never as a null recorder below
        final RecordingEncoder recorder = this.recordingEncoder;
        if (!alive) throw new IllegalStateException("UIContext #" + ID + " is already destroyed");
        suspended = false;
        this.recordingEncoder = null;

        // If the recorder overflowed, the UIContext is already being destroyed — abort. A normal close of the socket
        // that would resume it makes the terminal reload its page (terminal.ts socketListener)
        if (recorder.isOverflowed()) {
            log.warn("UIContext #{} resume aborted — recorder overflowed", ID);
            newSocket.close();
            return;
        }

        // Compact: merge consecutive updates, cancel create+remove pairs
        final int beforeSize = recorder.size();
        recorder.compact();
        log.info("UIContext #{} resumed — replaying {} entries (compacted from {})",
                ID, recorder.size(), beforeSize);

        // Swap back to real encoder and socket for flush path
        context.getWriter().setEncoder(newSocket);
        context.setSocket(newSocket);
        this.socket = newSocket;

        // Reset last received time so CommunicationSanityChecker doesn't immediately kill us
        onMessageReceived();

        acquire();
        try {
            // DICTIONARY_ADD frames still in flight when the old socket dropped never reached the
            // client: re-announce every entry on its next use instead of sending dangling refs.
            if (stringDictionary != null) stringDictionary.resetClientSync();

            final Txn txn = Txn.get();
            txn.begin(context);
            try {
                // Replay all buffered operations in order
                recorder.replayTo(newSocket);

                // Signal the client that reconnection succeeded, in a block of its own like CREATE_CONTEXT: the
                // terminal reads it only as the first model of a block, and the writer would put a WINDOW_ID first
                newSocket.beginObject();
                newSocket.encode(ServerToClientModel.RECONNECT_CONTEXT, ID);
                newSocket.endObject();

                txn.commit();
            } catch (final Throwable e) {
                log.error("Error during UIContext #{} resume replay", ID, e);
                txn.rollback();
            } finally {
                // Release recorder entries now that replay is done
                recorder.clear();
            }
        } finally {
            release();
        }
    }

    public boolean isSuspended() {
        return suspended;
    }

    /** True while an administrator keeps this context's client away ({@link SessionAdmin#holdReconnection}). */
    public boolean isReconnectionHeld() {
        return reconnectionHeld;
    }

    void setReconnectionHeld(final boolean held) {
        reconnectionHeld = held;
    }

    /** {@link SessionAdmin#dropConnection}: closes the socket as a network failure would. */
    void dropConnection() {
        socket.drop();
    }

    /**
     * {@link SessionAdmin#destroy}: tells a connected client to reload, then destroys. On a thread of its own, so that
     * the caller never holds its lock while taking this one (ADR-0001).
     */
    void destroyByAdministrator() {
        Thread.ofVirtual().start(() -> {
            if (!suspended) execute(this::close);
            destroy();
        });
    }

    /** As {@link #destroyByAdministrator}, the client given the state the application declares for a move. */
    void moveByAdministrator() {
        Thread.ofVirtual().start(() -> {
            if (!suspended) execute(() -> close(sealMovedState()));
            destroy();
        });
    }

    /** {@link SessionAdmin}'s read-only view of this context; safe from any thread. */
    SessionInfo snapshot() {
        // One read: the recorder exists exactly while the context is suspended (set before suspended, cleared after)
        final RecordingEncoder recorder = recordingEncoder;
        final SessionInfo.Suspension info = recorder == null ? null
                : new SessionInfo.Suspension(suspendedAt, suspensionTimeoutMs, recorder.getWrittenEntries(),
                    recorder.getHeldEntries(), configuration.getMaxRecordingEntries());
        final SessionInfo.State state = !alive ? SessionInfo.State.DESTROYED
                : recorder != null ? SessionInfo.State.SUSPENDED : SessionInfo.State.CONNECTED;
        return new SessionInfo(ID, state, getRoundtripLatency(), reconnectionHeld, info);
    }

    public ModelWriter getWriter() {
        return modelWriter;
    }

    public JsonProvider getJsonProvider() {
        return SHARED_JSON_PROVIDER;
    }

    /**
     * Gets the StringDictionary for protocol optimization.
     *
     * @return The StringDictionary, or null if disabled
     */
    public StringDictionary getStringDictionary() {
        return stringDictionary;
    }

    /**
     * The value of the given upgrade-request header (case-insensitive), captured at handshake time and
     * safe to read at any point in the session.
     *
     * @return the first header value, or null if absent
     */
    public String getHeader(final String name) {
        return upgradeRequestData.getHeader(name);
    }

    /**
     * The upgrade-request headers (keyed case-insensitively), captured at handshake time.
     *
     * @return the header map (never null)
     */
    public Map<String, List<String>> getHeaders() {
        return upgradeRequestData.getHeaders();
    }

    /**
     * The cookies of the WebSocket upgrade request, captured at handshake time. Note this is distinct
     * from {@link #getCookies()}, which returns the PonySDK {@link PCookies}.
     *
     * @return the upgrade-request cookies (never null)
     */
    public List<java.net.HttpCookie> getRequestCookies() {
        return upgradeRequestData.getCookies();
    }

    /**
     * The Host of the WebSocket upgrade request, captured at handshake time.
     *
     * @return the host, or null
     */
    public String getHost() {
        return upgradeRequestData.getHost();
    }

    /**
     * Whether the WebSocket upgrade request was received over a secure (TLS) transport, captured at
     * handshake time.
     */
    public boolean isSecure() {
        return upgradeRequestData.isSecure();
    }

    /**
     * The remote socket address of the connection, captured at handshake time.
     *
     * @return the remote socket address, or null
     */
    public java.net.SocketAddress getRemoteSocketAddress() {
        return upgradeRequestData.getRemoteSocketAddress();
    }

    @Override
    public boolean equals(final Object o) {
        return this == o; // every context has its own ID
    }

    @Override
    public int hashCode() {
        return ID;
    }

    @Override
    public String toString() {
        return "UIContext [ID=" + ID + ", alive=" + alive + "]";
    }

    /**
     * Adds a roundtrip latency value
     *
     * @param value the value
     */
    public void addRoundtripLatencyValue(final long value) {
        if (roundtripLatency == null) roundtripLatency = new Latency(10);
        roundtripLatency.add(value);
    }

    /**
     * Gets an average roundtrip latency from the last 10 measurements
     *
     * @return the lantency
     */
    /**
     * Protocol bytes sent to the terminal on the current connection, before permessage-deflate (the size the
     * binary protocol itself produces). Cheap: a counter of the flush path.
     */
    public long getProtocolBytesSent() {
        final WebSocket s = socket;
        return s != null ? s.getProtocolBytesSent() : 0;
    }

    /** Bytes sent on the wire on the current connection (framing + compressed payload), or -1 if unknown. */
    public long getWireBytesSent() {
        final WebSocket s = socket;
        return s != null ? s.getWireBytesSent() : -1;
    }

    /** Bytes received on the wire on the current connection, or -1 if unknown. */
    public long getWireBytesReceived() {
        final WebSocket s = socket;
        return s != null ? s.getWireBytesReceived() : -1;
    }

    /** Binary protocol version negotiated with the terminal (see {@link com.ponysdk.core.model.ProtocolVersion}). */
    public int getProtocolVersion() {
        final WebSocket s = socket;
        return s != null ? s.protocolVersion() : com.ponysdk.core.model.ProtocolVersion.V1;
    }

    public double getRoundtripLatency() {
        return roundtripLatency != null ? roundtripLatency.getValue() : 0;
    }

    /**
     * Adds a network latency value
     *
     * @param value the value
     */
    public void addNetworkLatencyValue(final long value) {
        if (networkLatency == null) networkLatency = new Latency(10);
        networkLatency.add(value);
    }

    /**
     * Gets an average network latency from the last 10 measurements
     *
     * @return the lantency
     */
    public double getNetworkLatency() {
        return networkLatency != null ? networkLatency.getValue() : 0;
    }

    /**
     * Adds a terminal latency value
     *
     * @param value the ping value
     */
    public void addTerminalLatencyValue(final long value) {
        if (terminalLatency == null) terminalLatency = new Latency(10);
        terminalLatency.add(value);
    }

    /**
     * Gets an average terminal latency from the last 10 measurements
     *
     * @return the lantency
     */
    public double getTerminalLatency() {
        return terminalLatency != null ? terminalLatency.getValue() : 0;
    }

    /** The average of the last values, up to its size: of fewer while it fills, not of zeros. */
    private static final class Latency {

        private int index = 0;
        private int count = 0;
        private long sum = 0;
        private final long[] values;

        private Latency(final int size) {
            values = new long[size];
        }

        public void add(final long value) {
            sum -= values[index];
            values[index] = value;
            sum += value;
            if (++index >= values.length) index = 0;
            if (count < values.length) count++;
        }

        public double getValue() {
            return (double) sum / count; // created on its first value
        }
    }

}
