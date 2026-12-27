package com.company.jmeter.apicapture;

import java.net.URI;

public class RequestInfo {
    private final String requestId;
    private final String transaction;
    private final String method;
    private final String url;
    private volatile String resourceType;
    private final double startTimestamp; // CDP monotonic timestamp (seconds)
    private final long epochStartTime;   // System epoch timestamp (ms) for JTL
    
    private double endTimestamp;
    private int status = 0;
    private boolean completed = false;
    private boolean failed = false;

    public RequestInfo(String requestId, String transaction, String method, String url, 
                       String resourceType, double startTimestamp, long epochStartTime) {
        this.requestId = requestId;
        this.transaction = transaction;
        this.method = method;
        this.url = url;
        this.resourceType = resourceType;
        this.startTimestamp = startTimestamp;
        this.epochStartTime = epochStartTime;
    }

    public long getDurationMs() {
        if (endTimestamp <= startTimestamp) {
            return 1L;
        }
        return Math.max(1L, Math.round((endTimestamp - startTimestamp) * 1000.0));
    }

    public String getPath() {
        try {
            URI uri = new URI(url);
            String path = uri.getPath();
            if (path == null || path.isEmpty()) {
                path = "/";
            }
            return path;
        } catch (Exception e) {
            return url;
        }
    }

    public boolean isApi() {
        if (resourceType == null) return false;
        String rt = resourceType.trim().toLowerCase();
        return "xhr".equals(rt) || "fetch".equals(rt) || "xmlhttprequest".equals(rt);
    }

    public String getRequestId() { return requestId; }
    public String getTransaction() { return transaction; }
    public String getMethod() { return method; }
    public String getUrl() { return url; }
    public String getResourceType() { return resourceType; }
    public void setResourceType(String resourceType) { this.resourceType = resourceType; }
    public long getEpochStartTime() { return epochStartTime; }
    
    public int getStatus() { return status; }
    public void setStatus(int status) { this.status = status; }

    public double getEndTimestamp() { return endTimestamp; }
    public void setEndTimestamp(double endTimestamp) { this.endTimestamp = endTimestamp; }

    public boolean isCompleted() { return completed; }
    public void setCompleted(boolean completed) { this.completed = completed; }

    public boolean isFailed() { return failed; }
    public void setFailed(boolean failed) { this.failed = failed; }
}