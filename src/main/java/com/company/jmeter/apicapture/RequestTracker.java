package com.company.jmeter.apicapture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

public class RequestTracker {

    private final Map<String, RequestInfo> activeRequests = new ConcurrentHashMap<>();
    private final List<RequestInfo> completedRequests = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, PageMetrics> pageMetricsMap = new ConcurrentHashMap<>();
    private final AtomicInteger pendingRequests = new AtomicInteger(0);

    private volatile String activeTransaction = null;
    private volatile boolean onlyCaptureXHRAndFetch = false;
    private volatile String customHostPathFilter = null;

    public void setOnlyCaptureXHRAndFetch(boolean onlyCaptureXHRAndFetch) {
        this.onlyCaptureXHRAndFetch = onlyCaptureXHRAndFetch;
    }

    public void setCustomHostPathFilter(String filter) {
        this.customHostPathFilter = (filter != null && !filter.trim().isEmpty()) ? filter.trim() : null;
    }

    public int getPendingRequestCount() {
        return Math.max(0, pendingRequests.get());
    }

    public PageMetrics getPageMetrics(String transactionName) {
        return transactionName != null ? pageMetricsMap.get(transactionName) : null;
    }

    public void startTransaction(String transactionName) {
        this.activeTransaction = transactionName;
        this.activeRequests.clear();
        this.completedRequests.clear();
        this.pendingRequests.set(0);
        if (transactionName != null) {
            pageMetricsMap.put(transactionName, new PageMetrics(transactionName));
        }
    }

    public void recordDomContentEvent(double timestampSec) {
        // Navigation timings are captured via Performance API in ApiCapturePlugin
    }

    public void recordLoadEvent(double timestampSec) {
        // Navigation timings are captured via Performance API in ApiCapturePlugin
    }

    // Matches CdpClient: tracker.requestStarted(requestId, httpMethod, url, type, timestamp)
    public void requestStarted(String requestId, String method, String url, String resourceType, double timestampSec) {
        String tx = this.activeTransaction;
        if (tx == null || requestId == null || url == null) {
            return;
        }

        PageMetrics pm = pageMetricsMap.get(tx);
        if (pm != null) {
            pm.incrementResourceType(resourceType);
        }

        if (onlyCaptureXHRAndFetch && !isApiResourceType(resourceType)) {
            return;
        }

        if (!matchesCustomFilter(url)) {
            return;
        }

        RequestInfo info = new RequestInfo(requestId, tx, method, url, resourceType, timestampSec, System.currentTimeMillis());
        RequestInfo previous = activeRequests.put(requestId, info);
        if (previous == null) {
            pendingRequests.incrementAndGet();
        }
    }

    // Matches CdpClient: tracker.responseReceived(requestId, status, type)
    public void responseReceived(String requestId, int statusCode, String type) {
        RequestInfo info = activeRequests.get(requestId);
        if (info != null) {
            info.setStatus(statusCode);
            if ("svg".equalsIgnoreCase(type) && !info.isApi()) {
                info.setResourceType("svg");
            }
        }
    }

    // Matches CdpClient: tracker.requestFinished(requestId, timestamp)
    public void requestFinished(String requestId, double timestampSec) {
        RequestInfo info = activeRequests.remove(requestId);
        if (info != null) {
            pendingRequests.decrementAndGet();
            info.setEndTimestamp(timestampSec);
            info.setCompleted(true);
            completedRequests.add(info);
        }
    }

    // Matches CdpClient: tracker.requestFailed(requestId, timestamp)
    public void requestFailed(String requestId, double timestampSec) {
        RequestInfo info = activeRequests.remove(requestId);
        if (info != null) {
            pendingRequests.decrementAndGet();
            info.setEndTimestamp(timestampSec);
            info.setFailed(true);
            completedRequests.add(info);
        }
    }

    public List<RequestInfo> stopTransaction() {
        List<RequestInfo> snapshot;
        synchronized (completedRequests) {
            snapshot = new ArrayList<>(completedRequests);
        }
        this.activeTransaction = null;
        this.activeRequests.clear();
        this.pendingRequests.set(0);
        return snapshot;
    }

    private boolean isApiResourceType(String resourceType) {
        if (resourceType == null) return false;
        String rt = resourceType.trim().toLowerCase();
        return "xhr".equals(rt) || "fetch".equals(rt) || "xmlhttprequest".equals(rt);
    }

    private boolean matchesCustomFilter(String url) {
        String filter = this.customHostPathFilter;
        if (filter == null || filter.isEmpty()) {
            return true;
        }
        String urlLower = url.toLowerCase();
        String[] tokens = filter.split("[,;\\n]+");
        for (String token : tokens) {
            String t = token.trim();
            if (t.isEmpty()) continue;
            if (t.startsWith("regex:")) {
                try {
                    if (Pattern.compile(t.substring(6), Pattern.CASE_INSENSITIVE).matcher(url).find()) {
                        return true;
                    }
                } catch (Exception ignored) {}
            } else if (urlLower.contains(t.toLowerCase())) {
                return true;
            }
        }
        return false;
    }
}