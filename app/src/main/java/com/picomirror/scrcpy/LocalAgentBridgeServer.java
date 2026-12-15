package com.picomirror.scrcpy;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Compact, zero-dependency local HTTP/1.1 + MCP JSON-RPC 2.0 server strictly bound to 127.0.0.1.
 * Exposes phone control, screen capture, UI hierarchy XML, and notification queries to local AI agents.
 */
public final class LocalAgentBridgeServer {

    public static final String SERVER_VERSION = "2.0.0";
    private static final String MCP_PROTOCOL_VERSION = "2024-11-05";
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 15_000;

    public interface Delegate {
        boolean isConnected();
        String getDeviceName();
        int getVideoWidth();
        int getVideoHeight();
        byte[] capturePng() throws IOException;
        String dumpUiXml() throws IOException;
        void tap(int x, int y);
        void swipe(int x1, int y1, int x2, int y2, int durationMs);
        void sendText(String text);
        void sendAction(String action);
        void sendKey(int keycode);
        void startApp(String pkg);
        List<NotificationParser.PhoneNotification> getRecentNotifications();
    }

    private final int configuredPort;
    private final String authToken;
    private final Delegate delegate;

    private volatile boolean running = false;
    private volatile int boundPort;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService workerPool;

    public LocalAgentBridgeServer(int port, String authToken, Delegate delegate) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("Invalid port: " + port);
        }
        if (delegate == null) {
            throw new IllegalArgumentException("delegate must not be null");
        }
        this.configuredPort = port;
        this.boundPort = port;
        this.authToken = authToken != null ? authToken.trim() : "";
        this.delegate = delegate;
    }

    public synchronized void start() throws IOException {
        if (running) {
            return;
        }
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        ServerSocket ss = new ServerSocket(configuredPort, 16, loopback);
        this.serverSocket = ss;
        this.boundPort = ss.getLocalPort();
        this.running = true;

        this.workerPool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "pico-agent-worker");
            t.setDaemon(true);
            return t;
        });

        Thread at = new Thread(() -> acceptLoop(ss), "pico-agent-accept");
        at.setDaemon(true);
        this.acceptThread = at;
        at.start();
    }

    public synchronized void stop() {
        running = false;
        ServerSocket ss = this.serverSocket;
        this.serverSocket = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {}
        }
        ExecutorService pool = this.workerPool;
        this.workerPool = null;
        if (pool != null) {
            pool.shutdownNow();
        }
        Thread at = this.acceptThread;
        this.acceptThread = null;
        if (at != null && at != Thread.currentThread()) {
            at.interrupt();
        }
    }

    public boolean isRunning() {
        return running && serverSocket != null && !serverSocket.isClosed();
    }

    public int getPort() {
        return boundPort;
    }

    private void acceptLoop(ServerSocket ss) {
        while (running && !ss.isClosed()) {
            try {
                Socket client = ss.accept();
                ExecutorService pool = this.workerPool;
                if (pool != null && !pool.isShutdown()) {
                    pool.execute(() -> handleClient(client));
                } else {
                    closeQuietly(client);
                }
            } catch (IOException e) {
                if (!running || ss.isClosed()) {
                    break;
                }
            }
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(SOCKET_TIMEOUT_MS);
            InputStream in = new BufferedInputStream(s.getInputStream(), 8192);
            OutputStream out = s.getOutputStream();

            HttpRequest req = readHttpRequest(in);
            if (req == null) {
                return;
            }

            if ("GET".equals(req.method) && "/health".equals(req.path)) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("ok", Boolean.TRUE);
                body.put("connected", delegate.isConnected());
                body.put("version", SERVER_VERSION);
                writeJsonResponse(out, 200, "OK", toJson(body));
                return;
            }

            if (!isAuthorized(req)) {
                writeErrorJson(out, 401, "Unauthorized", "Missing or invalid bearer token");
                return;
            }

            routeAuthorizedRequest(req, out);
        } catch (IOException ignored) {
            // Client closed or timed out
        } catch (Throwable t) {
            // Prevent worker thread crash
        }
    }

    private boolean isAuthorized(HttpRequest req) {
        if (authToken.isEmpty()) {
            return false;
        }
        String candidate = null;
        String authHeader = req.headers.get("authorization");
        if (authHeader != null) {
            String trimmed = authHeader.trim();
            if (trimmed.length() > 7 && trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
                candidate = trimmed.substring(7).trim();
            }
        }
        if (candidate == null || candidate.isEmpty()) {
            candidate = req.queryParams.get("token");
        }
        if (candidate == null || candidate.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
                authToken.getBytes(StandardCharsets.UTF_8),
                candidate.getBytes(StandardCharsets.UTF_8)
        );
    }

    private void routeAuthorizedRequest(HttpRequest req, OutputStream out) throws IOException {
        if ("GET".equals(req.method)) {
            switch (req.path) {
                case "/screen.png": {
                    if (!delegate.isConnected()) {
                        writeErrorJson(out, 503, "Service Unavailable", "Phone is not connected");
                        return;
                    }
                    try {
                        byte[] png = delegate.capturePng();
                        if (png == null || png.length == 0) {
                            writeErrorJson(out, 503, "Service Unavailable", "Empty screenshot");
                            return;
                        }
                        writeBytesResponse(out, 200, "OK", "image/png", png);
                    } catch (IOException e) {
                        writeErrorJson(out, 500, "Internal Server Error", safeMessage(e));
                    }
                    return;
                }
                case "/ui-tree": {
                    if (!delegate.isConnected()) {
                        writeErrorJson(out, 503, "Service Unavailable", "Phone is not connected");
                        return;
                    }
                    try {
                        String xml = delegate.dumpUiXml();
                        byte[] xmlBytes = (xml != null ? xml : "").getBytes(StandardCharsets.UTF_8);
                        writeBytesResponse(out, 200, "OK", "application/xml; charset=utf-8", xmlBytes);
                    } catch (IOException e) {
                        writeErrorJson(out, 500, "Internal Server Error", safeMessage(e));
                    }
                    return;
                }
                case "/notifications": {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("ok", Boolean.TRUE);
                    body.put("connected", delegate.isConnected());
                    body.put("notifications", serializeNotifications(delegate.getRecentNotifications()));
                    writeJsonResponse(out, 200, "OK", toJson(body));
                    return;
                }
                default:
                    writeErrorJson(out, 404, "Not Found", "Unknown endpoint: " + req.path);
                    return;
            }
        }

        if ("POST".equals(req.method)) {
            if ("/mcp".equals(req.path)) {
                handleMcpRequest(req.bodyText(), out);
                return;
            }

            Map<String, Object> payload;
            try {
                payload = parseJsonObjectOrEmpty(req.bodyText());
            } catch (IllegalArgumentException e) {
                writeErrorJson(out, 400, "Bad Request", "Invalid JSON body: " + e.getMessage());
                return;
            }

            switch (req.path) {
                case "/tap": {
                    if (!delegate.isConnected()) {
                        writeErrorJson(out, 503, "Service Unavailable", "Phone is not connected");
                        return;
                    }
                    Integer x = getOptionalInt(payload, "x");
                    Integer y = getOptionalInt(payload, "y");
                    if (x == null || y == null) {
                        writeErrorJson(out, 400, "Bad Request", "Required integer fields: x, y");
                        return;
                    }
                    delegate.tap(x, y);
                    writeOkJson(out);
                    return;
                }
                case "/swipe": {
                    if (!delegate.isConnected()) {
                        writeErrorJson(out, 503, "Service Unavailable", "Phone is not connected");
                        return;
                    }
                    Integer x1 = getOptionalInt(payload, "x1");
                    Integer y1 = getOptionalInt(payload, "y1");
                    Integer x2 = getOptionalInt(payload, "x2");
                    Integer y2 = getOptionalInt(payload, "y2");
                    if (x1 == null || y1 == null || x2 == null || y2 == null) {
                        writeErrorJson(out, 400, "Bad Request", "Required integer fields: x1, y1, x2, y2");
                        return;
                    }
                    Integer dur = getOptionalInt(payload, "durationMs");
                    if (dur == null) {
                        dur = getOptionalInt(payload, "duration_ms");
                    }
                    int durationMs = dur != null ? Math.max(20, Math.min(10_000, dur)) : 300;
                    delegate.swipe(x1, y1, x2, y2, durationMs);
                    writeOkJson(out);
                    return;
                }
                case "/text": {
                    if (!delegate.isConnected()) {
                        writeErrorJson(out, 503, "Service Unavailable", "Phone is not connected");
                        return;
                    }
                    String text = getOptionalString(payload, "text");
                    if (text == null) {
                        writeErrorJson(out, 400, "Bad Request", "Required string field: text");
                        return;
                    }
                    delegate.sendText(text);
                    writeOkJson(out);
                    return;
                }
                case "/key": {
                    if (!delegate.isConnected()) {
                        writeErrorJson(out, 503, "Service Unavailable", "Phone is not connected");
                        return;
                    }
                    String action = getOptionalString(payload, "action");
                    Integer keycode = getOptionalInt(payload, "keycode");
                    if (action != null && !action.isEmpty()) {
                        delegate.sendAction(action);
                        writeOkJson(out);
                        return;
                    }
                    if (keycode != null) {
                        delegate.sendKey(keycode);
                        writeOkJson(out);
                        return;
                    }
                    writeErrorJson(out, 400, "Bad Request", "Required field: keycode or action");
                    return;
                }
                case "/app": {
                    if (!delegate.isConnected()) {
                        writeErrorJson(out, 503, "Service Unavailable", "Phone is not connected");
                        return;
                    }
                    String pkg = getFirstString(payload, "package", "packageName", "app");
                    if (pkg == null || pkg.trim().isEmpty()) {
                        writeErrorJson(out, 400, "Bad Request", "Required string field: package");
                        return;
                    }
                    delegate.startApp(pkg.trim());
                    writeOkJson(out);
                    return;
                }
                default:
                    writeErrorJson(out, 404, "Not Found", "Unknown endpoint: " + req.path);
                    return;
            }
        }

        writeErrorJson(out, 405, "Method Not Allowed", "Unsupported HTTP method: " + req.method);
    }

    // =========================================================================
    // MCP JSON-RPC 2.0 Endpoint (/mcp)
    // =========================================================================

    private void handleMcpRequest(String rawBody, OutputStream out) throws IOException {
        Object parsed;
        try {
            parsed = parseJson(rawBody);
        } catch (IllegalArgumentException e) {
            writeJsonResponse(out, 200, "OK", toJson(jsonRpcError(null, -32700, "Parse error: " + e.getMessage())));
            return;
        }
        if (!(parsed instanceof Map)) {
            writeJsonResponse(out, 200, "OK", toJson(jsonRpcError(null, -32600, "Invalid JSON-RPC request")));
            return;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> rpc = (Map<String, Object>) parsed;
        Object id = rpc.get("id");
        boolean hasId = rpc.containsKey("id");
        String method = getOptionalString(rpc, "method");
        if (method == null || method.isEmpty()) {
            writeJsonResponse(out, 200, "OK", toJson(jsonRpcError(id, -32600, "Missing method")));
            return;
        }

        // JSON-RPC notifications (no id, or notifications/*) receive 202 Accepted
        if (!hasId || method.startsWith("notifications/")) {
            writeBytesResponse(out, 202, "Accepted", "application/json; charset=utf-8", new byte[0]);
            return;
        }

        switch (method) {
            case "initialize": {
                Map<String, Object> serverInfo = new LinkedHashMap<>();
                serverInfo.put("name", "picophone-mirror");
                serverInfo.put("version", SERVER_VERSION);

                Map<String, Object> capabilities = new LinkedHashMap<>();
                capabilities.put("tools", Collections.emptyMap());

                Map<String, Object> result = new LinkedHashMap<>();
                result.put("protocolVersion", MCP_PROTOCOL_VERSION);
                result.put("capabilities", capabilities);
                result.put("serverInfo", serverInfo);
                writeJsonResponse(out, 200, "OK", toJson(jsonRpcResult(id, result)));
                return;
            }
            case "ping": {
                writeJsonResponse(out, 200, "OK", toJson(jsonRpcResult(id, Collections.emptyMap())));
                return;
            }
            case "tools/list": {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("tools", buildMcpToolDefinitions());
                writeJsonResponse(out, 200, "OK", toJson(jsonRpcResult(id, result)));
                return;
            }
            case "tools/call": {
                Map<String, Object> params = asObjectMap(rpc.get("params"));
                String toolName = getOptionalString(params, "name");
                Map<String, Object> args = asObjectMap(params.get("arguments"));
                if (toolName == null || toolName.isEmpty()) {
                    writeJsonResponse(out, 200, "OK", toJson(jsonRpcError(id, -32602, "Missing params.name")));
                    return;
                }
                Map<String, Object> toolResult = executeMcpTool(toolName, args);
                writeJsonResponse(out, 200, "OK", toJson(jsonRpcResult(id, toolResult)));
                return;
            }
            default:
                writeJsonResponse(out, 200, "OK", toJson(jsonRpcError(id, -32601, "Method not found: " + method)));
        }
    }

    private Map<String, Object> executeMcpTool(String name, Map<String, Object> args) {
        try {
            switch (name) {
                case "phone_info": {
                    Map<String, Object> info = new LinkedHashMap<>();
                    info.put("connected", delegate.isConnected());
                    info.put("deviceName", delegate.getDeviceName() != null ? delegate.getDeviceName() : "");
                    info.put("width", delegate.getVideoWidth());
                    info.put("height", delegate.getVideoHeight());
                    info.put("version", SERVER_VERSION);
                    return mcpTextResult(toJson(info), false);
                }
                case "phone_screenshot": {
                    if (!delegate.isConnected()) {
                        return mcpTextResult("Phone is not connected", true);
                    }
                    byte[] png = delegate.capturePng();
                    if (png == null || png.length == 0) {
                        return mcpTextResult("Failed to capture screenshot", true);
                    }
                    Map<String, Object> imgBlock = new LinkedHashMap<>();
                    imgBlock.put("type", "image");
                    imgBlock.put("data", Base64.getEncoder().encodeToString(png));
                    imgBlock.put("mimeType", "image/png");
                    Map<String, Object> res = new LinkedHashMap<>();
                    res.put("content", Collections.singletonList(imgBlock));
                    return res;
                }
                case "phone_ui_tree": {
                    if (!delegate.isConnected()) {
                        return mcpTextResult("Phone is not connected", true);
                    }
                    String xml = delegate.dumpUiXml();
                    return mcpTextResult(xml != null ? xml : "", false);
                }
                case "phone_tap": {
                    if (!delegate.isConnected()) {
                        return mcpTextResult("Phone is not connected", true);
                    }
                    Integer x = getOptionalInt(args, "x");
                    Integer y = getOptionalInt(args, "y");
                    if (x == null || y == null) {
                        return mcpTextResult("Missing required integer parameters: x, y", true);
                    }
                    delegate.tap(x, y);
                    return mcpTextResult("Tapped (" + x + ", " + y + ")", false);
                }
                case "phone_swipe": {
                    if (!delegate.isConnected()) {
                        return mcpTextResult("Phone is not connected", true);
                    }
                    Integer x1 = getOptionalInt(args, "x1");
                    Integer y1 = getOptionalInt(args, "y1");
                    Integer x2 = getOptionalInt(args, "x2");
                    Integer y2 = getOptionalInt(args, "y2");
                    if (x1 == null || y1 == null || x2 == null || y2 == null) {
                        return mcpTextResult("Missing required integer parameters: x1, y1, x2, y2", true);
                    }
                    Integer dur = getOptionalInt(args, "durationMs");
                    if (dur == null) {
                        dur = getOptionalInt(args, "duration_ms");
                    }
                    int durationMs = dur != null ? Math.max(20, Math.min(10_000, dur)) : 300;
                    delegate.swipe(x1, y1, x2, y2, durationMs);
                    return mcpTextResult("Swiped (" + x1 + "," + y1 + ") -> (" + x2 + "," + y2 + ") in " + durationMs + "ms", false);
                }
                case "phone_text": {
                    if (!delegate.isConnected()) {
                        return mcpTextResult("Phone is not connected", true);
                    }
                    String text = getOptionalString(args, "text");
                    if (text == null) {
                        return mcpTextResult("Missing required string parameter: text", true);
                    }
                    delegate.sendText(text);
                    return mcpTextResult("Sent text (" + text.length() + " chars)", false);
                }
                case "phone_action": {
                    if (!delegate.isConnected()) {
                        return mcpTextResult("Phone is not connected", true);
                    }
                    String action = getOptionalString(args, "action");
                    Integer keycode = getOptionalInt(args, "keycode");
                    if (action != null && !action.trim().isEmpty()) {
                        delegate.sendAction(action.trim());
                        return mcpTextResult("Executed action: " + action.trim(), false);
                    }
                    if (keycode != null) {
                        delegate.sendKey(keycode);
                        return mcpTextResult("Sent keycode: " + keycode, false);
                    }
                    return mcpTextResult("Missing required parameter: action", true);
                }
                case "phone_start_app": {
                    if (!delegate.isConnected()) {
                        return mcpTextResult("Phone is not connected", true);
                    }
                    String pkg = getFirstString(args, "package", "packageName", "app");
                    if (pkg == null || pkg.trim().isEmpty()) {
                        return mcpTextResult("Missing required string parameter: package", true);
                    }
                    delegate.startApp(pkg.trim());
                    return mcpTextResult("Launched app: " + pkg.trim(), false);
                }
                case "phone_notifications": {
                    List<Map<String, Object>> items = serializeNotifications(delegate.getRecentNotifications());
                    Map<String, Object> wrapper = new LinkedHashMap<>();
                    wrapper.put("notifications", items);
                    return mcpTextResult(toJson(wrapper), false);
                }
                default:
                    return mcpTextResult("Unknown tool: " + name, true);
            }
        } catch (Throwable t) {
            return mcpTextResult("Tool execution error: " + safeMessage(t), true);
        }
    }

    private static List<Map<String, Object>> buildMcpToolDefinitions() {
        List<Map<String, Object>> tools = new ArrayList<>();
        tools.add(toolDef("phone_info",
                "Get connected phone status, device name, and display resolution.",
                schemaObject(Collections.emptyMap(), Collections.emptyList())));
        tools.add(toolDef("phone_screenshot",
                "Capture the current phone screen as a PNG image.",
                schemaObject(Collections.emptyMap(), Collections.emptyList())));
        tools.add(toolDef("phone_ui_tree",
                "Dump the current Android UI view hierarchy XML via uiautomator.",
                schemaObject(Collections.emptyMap(), Collections.emptyList())));

        Map<String, Object> tapProps = new LinkedHashMap<>();
        tapProps.put("x", schemaProp("integer", "X coordinate in phone screen pixels"));
        tapProps.put("y", schemaProp("integer", "Y coordinate in phone screen pixels"));
        tools.add(toolDef("phone_tap",
                "Tap on the phone screen at pixel coordinates (x, y).",
                schemaObject(tapProps, Arrays.asList("x", "y"))));

        Map<String, Object> swipeProps = new LinkedHashMap<>();
        swipeProps.put("x1", schemaProp("integer", "Start X coordinate"));
        swipeProps.put("y1", schemaProp("integer", "Start Y coordinate"));
        swipeProps.put("x2", schemaProp("integer", "End X coordinate"));
        swipeProps.put("y2", schemaProp("integer", "End Y coordinate"));
        swipeProps.put("durationMs", schemaProp("integer", "Swipe duration in milliseconds (default 300)"));
        tools.add(toolDef("phone_swipe",
                "Swipe on the phone screen from (x1, y1) to (x2, y2).",
                schemaObject(swipeProps, Arrays.asList("x1", "y1", "x2", "y2"))));

        Map<String, Object> textProps = new LinkedHashMap<>();
        textProps.put("text", schemaProp("string", "Text to type or paste into the focused input field"));
        tools.add(toolDef("phone_text",
                "Type text on the phone (supports ASCII and Unicode/Chinese).",
                schemaObject(textProps, Collections.singletonList("text"))));

        Map<String, Object> actionProps = new LinkedHashMap<>();
        actionProps.put("action", schemaProp("string",
                "Action name: home, back, recents, power, wake, sleep, volume_up, volume_down, rotate, expand_notifications, collapse_panels, screen_off, screen_on, unlock_bouncer"));
        tools.add(toolDef("phone_action",
                "Perform a system navigation or control action on the phone.",
                schemaObject(actionProps, Collections.singletonList("action"))));

        Map<String, Object> appProps = new LinkedHashMap<>();
        appProps.put("package", schemaProp("string", "Android package name, e.g. com.tencent.mm"));
        tools.add(toolDef("phone_start_app",
                "Launch an Android application on the phone by package name.",
                schemaObject(appProps, Collections.singletonList("package"))));

        tools.add(toolDef("phone_notifications",
                "List recent phone notifications and any detected OTP verification codes.",
                schemaObject(Collections.emptyMap(), Collections.emptyList())));
        return tools;
    }

    private static Map<String, Object> toolDef(String name, String description, Map<String, Object> inputSchema) {
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("name", name);
        def.put("description", description);
        def.put("inputSchema", inputSchema);
        return def;
    }

    private static Map<String, Object> schemaObject(Map<String, Object> properties, List<String> required) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("properties", properties);
        if (required != null && !required.isEmpty()) {
            s.put("required", required);
        }
        return s;
    }

    private static Map<String, Object> schemaProp(String type, String description) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", type);
        p.put("description", description);
        return p;
    }

    private static Map<String, Object> mcpTextResult(String text, boolean isError) {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "text");
        block.put("text", text != null ? text : "");
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("content", Collections.singletonList(block));
        if (isError) {
            res.put("isError", Boolean.TRUE);
        }
        return res;
    }

    private static Map<String, Object> jsonRpcResult(Object id, Object result) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);
        resp.put("result", result);
        return resp;
    }

    private static Map<String, Object> jsonRpcError(Object id, int code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", message);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);
        resp.put("error", err);
        return resp;
    }

    private static List<Map<String, Object>> serializeNotifications(
            List<NotificationParser.PhoneNotification> list
    ) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (list == null) {
            return out;
        }
        for (NotificationParser.PhoneNotification n : list) {
            if (n == null) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", n.key);
            item.put("packageName", n.packageName);
            item.put("title", n.title);
            item.put("text", n.text);
            item.put("otpCode", n.otpCode);
            item.put("postTime", n.postTime);
            out.add(item);
        }
        return out;
    }

    // =========================================================================
    // Minimal Pure-Java HTTP/1.1 Parser & Writer
    // =========================================================================

    private static final class HttpRequest {
        final String method;
        final String path;
        final Map<String, String> queryParams;
        final Map<String, String> headers;
        final byte[] body;

        HttpRequest(
                String method,
                String path,
                Map<String, String> queryParams,
                Map<String, String> headers,
                byte[] body
        ) {
            this.method = method;
            this.path = path;
            this.queryParams = queryParams;
            this.headers = headers;
            this.body = body;
        }

        String bodyText() {
            return body.length == 0 ? "" : new String(body, StandardCharsets.UTF_8);
        }
    }

    private static HttpRequest readHttpRequest(InputStream in) throws IOException {
        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
        int state = 0; // tracks \r\n\r\n
        while (headerBuf.size() < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b < 0) {
                return null;
            }
            headerBuf.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = (b == '\r') ? 1 : 0;
        }
        if (state != 3) {
            throw new IOException("Malformed or oversized HTTP headers");
        }

        String headerStr = new String(headerBuf.toByteArray(), StandardCharsets.ISO_8859_1);
        String[] lines = headerStr.split("\\r\\n");
        if (lines.length == 0 || lines[0].trim().isEmpty()) {
            return null;
        }

        String[] reqParts = lines[0].split(" ");
        if (reqParts.length < 2) {
            throw new IOException("Invalid HTTP request line");
        }
        String method = reqParts[0].trim().toUpperCase(Locale.US);
        String rawTarget = reqParts[1].trim();

        String path = rawTarget;
        Map<String, String> queryParams = new HashMap<>();
        int qIdx = rawTarget.indexOf('?');
        if (qIdx >= 0) {
            path = rawTarget.substring(0, qIdx);
            parseQueryString(rawTarget.substring(qIdx + 1), queryParams);
        }

        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                String v = line.substring(colon + 1).trim();
                headers.put(k, v);
            }
        }

        int contentLength = 0;
        String clHeader = headers.get("content-length");
        if (clHeader != null && !clHeader.isEmpty()) {
            try {
                contentLength = Integer.parseInt(clHeader);
            } catch (NumberFormatException e) {
                throw new IOException("Invalid Content-Length");
            }
            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                throw new IOException("Body too large: " + contentLength);
            }
        }

        byte[] body = new byte[contentLength];
        if (contentLength > 0) {
            ScrcpyProtocol.readFully(in, body, 0, contentLength);
        }

        return new HttpRequest(method, path, queryParams, headers, body);
    }

    private static void parseQueryString(String qs, Map<String, String> out) {
        if (qs == null || qs.isEmpty()) return;
        String[] pairs = qs.split("&");
        for (String pair : pairs) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            out.put(urlDecodeSafe(k), urlDecodeSafe(v));
        }
    }

    private static String urlDecodeSafe(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return s;
        }
    }

    private static void writeOkJson(OutputStream out) throws IOException {
        writeJsonResponse(out, 200, "OK", "{\"ok\":true}");
    }

    private static void writeErrorJson(OutputStream out, int status, String reason, String message) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", Boolean.FALSE);
        body.put("error", message != null ? message : reason);
        writeJsonResponse(out, status, reason, toJson(body));
    }

    private static void writeJsonResponse(OutputStream out, int status, String reason, String json) throws IOException {
        writeBytesResponse(
                out,
                status,
                reason,
                "application/json; charset=utf-8",
                json.getBytes(StandardCharsets.UTF_8)
        );
    }

    private static void writeBytesResponse(
            OutputStream out,
            int status,
            String reason,
            String contentType,
            byte[] body
    ) throws IOException {
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");
        hdr.append("Content-Type: ").append(contentType).append("\r\n");
        hdr.append("Content-Length: ").append(body.length).append("\r\n");
        hdr.append("Cache-Control: no-store\r\n");
        hdr.append("Connection: close\r\n");
        hdr.append("\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    // =========================================================================
    // Minimal Pure-Java JSON Parser & Serializer (ZERO org.json dependency)
    // =========================================================================

    static Object parseJson(String text) {
        if (text == null) {
            throw new IllegalArgumentException("null JSON");
        }
        JsonParser parser = new JsonParser(text);
        Object val = parser.parseValue();
        parser.skipWhitespace();
        if (parser.pos < parser.len) {
            throw new IllegalArgumentException("Unexpected trailing content at " + parser.pos);
        }
        return val;
    }

    private static Map<String, Object> parseJsonObjectOrEmpty(String text) {
        if (text == null || text.trim().isEmpty()) {
            return Collections.emptyMap();
        }
        Object obj = parseJson(text);
        if (!(obj instanceof Map)) {
            throw new IllegalArgumentException("Expected JSON object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) obj;
        return map;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObjectMap(Object obj) {
        if (obj instanceof Map) {
            return (Map<String, Object>) obj;
        }
        return Collections.emptyMap();
    }

    private static String getOptionalString(Map<String, Object> map, String key) {
        Object v = map.get(key);
        if (v == null) return null;
        return String.valueOf(v);
    }

    private static String getFirstString(Map<String, Object> map, String... keys) {
        for (String k : keys) {
            String v = getOptionalString(map, k);
            if (v != null && !v.isEmpty()) {
                return v;
            }
        }
        return null;
    }

    private static Integer getOptionalInt(Map<String, Object> map, String key) {
        Object v = map.get(key);
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        if (v instanceof String) {
            try {
                return Integer.parseInt(((String) v).trim());
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    static String toJson(Object value) {
        StringBuilder sb = new StringBuilder();
        writeJsonValue(sb, value);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void writeJsonValue(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Boolean || value instanceof Number) {
            sb.append(value.toString());
        } else if (value instanceof String) {
            writeJsonString(sb, (String) value);
        } else if (value instanceof Map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<Object, Object> e : ((Map<Object, Object>) value).entrySet()) {
                if (!first) sb.append(',');
                first = false;
                writeJsonString(sb, String.valueOf(e.getKey()));
                sb.append(':');
                writeJsonValue(sb, e.getValue());
            }
            sb.append('}');
        } else if (value instanceof List) {
            sb.append('[');
            boolean first = true;
            for (Object item : (List<Object>) value) {
                if (!first) sb.append(',');
                first = false;
                writeJsonValue(sb, item);
            }
            sb.append(']');
        } else {
            writeJsonString(sb, String.valueOf(value));
        }
    }

    private static void writeJsonString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
    }

    private static final class JsonParser {
        final String s;
        final int len;
        int pos = 0;

        JsonParser(String s) {
            this.s = s;
            this.len = s.length();
        }

        void skipWhitespace() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        Object parseValue() {
            skipWhitespace();
            if (pos >= len) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            char c = s.charAt(pos);
            switch (c) {
                case '{': return parseObject();
                case '[': return parseArray();
                case '"': return parseString();
                case 't': return parseLiteral("true", Boolean.TRUE);
                case 'f': return parseLiteral("false", Boolean.FALSE);
                case 'n': return parseLiteral("null", null);
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        return parseNumber();
                    }
                    throw new IllegalArgumentException("Unexpected char '" + c + "' at " + pos);
            }
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (pos < len && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (pos >= len || s.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected string key at " + pos);
                }
                String key = parseString();
                skipWhitespace();
                if (pos >= len || s.charAt(pos) != ':') {
                    throw new IllegalArgumentException("Expected ':' at " + pos);
                }
                pos++;
                Object val = parseValue();
                map.put(key, val);
                skipWhitespace();
                if (pos >= len) {
                    throw new IllegalArgumentException("Unterminated object");
                }
                char next = s.charAt(pos++);
                if (next == '}') {
                    return map;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("Expected ',' or '}' at " + (pos - 1));
                }
            }
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (pos < len && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWhitespace();
                if (pos >= len) {
                    throw new IllegalArgumentException("Unterminated array");
                }
                char next = s.charAt(pos++);
                if (next == ']') {
                    return list;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("Expected ',' or ']' at " + (pos - 1));
                }
            }
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= len) {
                        throw new IllegalArgumentException("Unterminated escape");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u': {
                            if (pos + 4 > len) {
                                throw new IllegalArgumentException("Invalid unicode escape");
                            }
                            String hex = s.substring(pos, pos + 4);
                            pos += 4;
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                            } catch (NumberFormatException e) {
                                throw new IllegalArgumentException("Invalid unicode hex: " + hex);
                            }
                            break;
                        }
                        default:
                            throw new IllegalArgumentException("Invalid escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        private Object parseLiteral(String lit, Object value) {
            if (s.regionMatches(pos, lit, 0, lit.length())) {
                pos += lit.length();
                return value;
            }
            throw new IllegalArgumentException("Invalid literal at " + pos);
        }

        private Number parseNumber() {
            int start = pos;
            if (pos < len && s.charAt(pos) == '-') pos++;
            boolean isFloat = false;
            while (pos < len && Character.isDigit(s.charAt(pos))) pos++;
            if (pos < len && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                while (pos < len && Character.isDigit(s.charAt(pos))) pos++;
            }
            if (pos < len && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < len && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                while (pos < len && Character.isDigit(s.charAt(pos))) pos++;
            }
            String numStr = s.substring(start, pos);
            try {
                return isFloat ? Double.valueOf(numStr) : Long.valueOf(numStr);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid number: " + numStr);
            }
        }
    }

    private static String safeMessage(Throwable t) {
        if (t == null) return "unknown error";
        String m = t.getMessage();
        return (m != null && !m.isEmpty()) ? m : t.getClass().getSimpleName();
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {}
        }
    }
}
