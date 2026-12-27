package com.company.jmeter.apicapture;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class CdpClient extends WebSocketClient {
    private static final Logger log = LoggerFactory.getLogger(CdpClient.class);
    private static final int CMD_DIRECT_NETWORK_ENABLE = 1;
    private static final int CMD_DIRECT_PAGE_ENABLE = 2;
    private static final int CMD_SET_AUTO_ATTACH = 10;
    private static final int CMD_GET_TARGETS = 11;

    private final RequestTracker tracker;
    private final ObjectMapper mapper = new ObjectMapper();
    private final CountDownLatch enableLatch = new CountDownLatch(1);
    private final AtomicInteger nextCmdId = new AtomicInteger(100);
    private final Set<Integer> networkEnableIds = Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());
    private final Set<String> attachedSessions = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    public CdpClient(URI serverUri, RequestTracker tracker) {
        super(serverUri);
        this.tracker = tracker;
    }

    @Override
    public void onOpen(ServerHandshake handshakedata) {
        log.info("Connected to Chrome DevTools WebSocket: {}", getURI());
        networkEnableIds.add(CMD_DIRECT_NETWORK_ENABLE);
        sendCommand(CMD_DIRECT_NETWORK_ENABLE, null, "Network.enable", null);
        sendCommand(CMD_DIRECT_PAGE_ENABLE, null, "Page.enable", null);

        // Selenium 4 se:cdp typically exposes /devtools/browser/<id>; attach to page targets with flatten=true
        String path = getURI() != null && getURI().getPath() != null ? getURI().getPath() : "";
        if (!path.contains("/devtools/page/")) {
            ObjectNode autoAttachParams = mapper.createObjectNode();
            autoAttachParams.put("autoAttach", true);
            autoAttachParams.put("waitForDebuggerOnStart", false);
            autoAttachParams.put("flatten", true);
            sendCommand(CMD_SET_AUTO_ATTACH, null, "Target.setAutoAttach", autoAttachParams);
            sendCommand(CMD_GET_TARGETS, null, "Target.getTargets", null);
        }
    }

    @Override
    public void onMessage(String message) {
        try {
            JsonNode root = mapper.readTree(message);

            if (root.has("id")) {
                int id = root.get("id").asInt();
                boolean hasError = root.has("error") && !root.get("error").isNull();

                if (networkEnableIds.remove(id)) {
                    if (!hasError) {
                        enableLatch.countDown();
                    } else {
                        log.debug("CDP Network.enable (id={}) returned error: {}", id, root.get("error"));
                    }
                    return;
                }

                if (id == CMD_GET_TARGETS && !hasError) {
                    handleGetTargetsResult(root.path("result"));
                    return;
                }

                if (!hasError && root.path("result").hasNonNull("sessionId")) {
                    enableDomainsForSession(root.path("result").get("sessionId").asText(), false);
                }
                return;
            }

            if (!root.has("method")) {
                return;
            }

            String method = root.get("method").asText();
            JsonNode params = root.get("params");
            if (params == null) {
                return;
            }

            switch (method) {
                case "Target.attachedToTarget":
                    handleTargetAttached(params);
                    break;
                case "Network.requestWillBeSent":
                    handleRequestWillBeSent(params);
                    break;
                case "Network.responseReceived":
                    handleResponseReceived(params);
                    break;
                case "Network.loadingFinished":
                    handleLoadingFinished(params);
                    break;
                case "Network.loadingFailed":
                    handleLoadingFailed(params);
                    break;
                case "Page.domContentEventFired":
                    tracker.recordDomContentEvent(params.path("timestamp").asDouble(0.0));
                    break;
                case "Page.loadEventFired":
                    tracker.recordLoadEvent(params.path("timestamp").asDouble(0.0));
                    break;
                default:
                    break;
            }
        } catch (Exception e) {
            log.debug("Failed to parse CDP message: {}", e.getMessage());
        }
    }

    private void handleGetTargetsResult(JsonNode result) {
        JsonNode infos = result.path("targetInfos");
        if (!infos.isArray()) {
            return;
        }
        for (JsonNode target : infos) {
            String type = target.path("type").asText("");
            String targetId = target.path("targetId").asText(null);
            if (targetId != null && ("page".equals(type) || "iframe".equals(type))) {
                ObjectNode params = mapper.createObjectNode();
                params.put("targetId", targetId);
                params.put("flatten", true);
                sendCommand(nextCmdId.incrementAndGet(), null, "Target.attachToTarget", params);
            }
        }
    }

    private void handleTargetAttached(JsonNode params) {
        String sessionId = params.path("sessionId").asText(null);
        String targetType = params.path("targetInfo").path("type").asText("");
        boolean waiting = params.path("waitingForDebugger").asBoolean(false);
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        if ("page".equals(targetType) || "iframe".equals(targetType) || targetType.isEmpty()) {
            enableDomainsForSession(sessionId, waiting);
        } else if (waiting) {
            sendCommand(nextCmdId.incrementAndGet(), sessionId, "Runtime.runIfWaitingForDebugger", null);
        }
    }

    private void enableDomainsForSession(String sessionId, boolean runIfWaiting) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        if (attachedSessions.add(sessionId)) {
            int netId = nextCmdId.incrementAndGet();
            networkEnableIds.add(netId);
            sendCommand(netId, sessionId, "Network.enable", null);
            sendCommand(nextCmdId.incrementAndGet(), sessionId, "Page.enable", null);
            log.debug("Enabled Network & Page CDP domains on target session {}", sessionId);
        }
        if (runIfWaiting) {
            sendCommand(nextCmdId.incrementAndGet(), sessionId, "Runtime.runIfWaitingForDebugger", null);
        }
    }

    private void sendCommand(int id, String sessionId, String method, ObjectNode params) {
        try {
            ObjectNode cmd = mapper.createObjectNode();
            cmd.put("id", id);
            if (sessionId != null) {
                cmd.put("sessionId", sessionId);
            }
            cmd.put("method", method);
            if (params != null) {
                cmd.set("params", params);
            }
            send(mapper.writeValueAsString(cmd));
        } catch (Exception e) {
            log.debug("Failed to send CDP command {}: {}", method, e.getMessage());
        }
    }

    private void handleRequestWillBeSent(JsonNode params) {
        String requestId = params.path("requestId").asText(null);
        double timestamp = params.path("timestamp").asDouble(0.0);
        String rawType = params.path("type").asText("Other");

        JsonNode request = params.path("request");
        String url = request.path("url").asText(null);
        String httpMethod = request.path("method").asText("GET");

        if (requestId != null && url != null) {
            String normalizedType = normalizeResourceType(rawType, url, null);
            tracker.requestStarted(requestId, httpMethod, url, normalizedType, timestamp);
        }
    }

    private void handleResponseReceived(JsonNode params) {
        String requestId = params.path("requestId").asText(null);
        String rawType = params.path("type").asText("Other");
        JsonNode response = params.path("response");
        int status = response.path("status").asInt(200);
        String mimeType = response.path("mimeType").asText("");
        String url = response.path("url").asText(null);

        if (requestId != null) {
            String normalizedType = normalizeResourceType(rawType, url, mimeType);
            tracker.responseReceived(requestId, status, normalizedType);
        }
    }

    private static String normalizeResourceType(String rawType, String url, String mimeType) {
        String rt = (rawType != null && !rawType.trim().isEmpty()) ? rawType.trim().toLowerCase() : "other";
        if ("xmlhttprequest".equals(rt)) {
            rt = "xhr";
        }
        if (!"xhr".equals(rt) && !"fetch".equals(rt)) {
            if (mimeType != null && mimeType.toLowerCase().contains("image/svg+xml")) {
                return "svg";
            }
            if (isSvgUrl(url)) {
                return "svg";
            }
        }
        return rt;
    }

    private static boolean isSvgUrl(String url) {
        if (url == null || url.isEmpty()) {
            return false;
        }
        String lower = url.toLowerCase();
        if (lower.startsWith("data:image/svg+xml")) {
            return true;
        }
        int q = lower.indexOf('?');
        if (q >= 0) lower = lower.substring(0, q);
        int h = lower.indexOf('#');
        if (h >= 0) lower = lower.substring(0, h);
        return lower.endsWith(".svg") || lower.endsWith(".svgz");
    }

    private void handleLoadingFinished(JsonNode params) {
        String requestId = params.path("requestId").asText(null);
        double timestamp = params.path("timestamp").asDouble(0.0);

        if (requestId != null) {
            tracker.requestFinished(requestId, timestamp);
        }
    }

    private void handleLoadingFailed(JsonNode params) {
        String requestId = params.path("requestId").asText(null);
        double timestamp = params.path("timestamp").asDouble(0.0);

        if (requestId != null) {
            tracker.requestFailed(requestId, timestamp);
        }
    }

    public boolean awaitNetworkEnable(long timeoutMs) throws InterruptedException {
        return enableLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void onClose(int code, String reason, boolean remote) {
        log.info("CDP WebSocket closed: code={}, reason={}", code, reason);
    }

    @Override
    public void onError(Exception ex) {
        log.error("CDP WebSocket error", ex);
    }
}