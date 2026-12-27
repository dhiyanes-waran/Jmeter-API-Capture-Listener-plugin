package com.company.jmeter.apicapture;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class PageMetrics {
    private final String transactionName;
    private volatile long domLoadedMs = 0L;
    private volatile long loadTimeMs = 0L;
    private volatile String jsHeapMb = "0.00";
    private volatile int iteration = 1;
    private volatile String currentUrl = "";
    private volatile int fallbackResourceCount = 0;
    private final Map<String, Integer> resourceCounts = new ConcurrentHashMap<>();

    public PageMetrics(String transactionName) {
        this.transactionName = transactionName;
    }

    public String getTransactionName() { return transactionName; }
    public long getDomLoadedMs() { return domLoadedMs; }
    public long getLoadTimeMs() { return loadTimeMs; }
    public String getJsHeapMb() { return jsHeapMb; }
    public int getIteration() { return iteration; }
    public String getCurrentUrl() { return currentUrl; }
    public Map<String, Integer> getResourceCounts() { return Collections.unmodifiableMap(resourceCounts); }

    public void setNavigationTimings(long domLoadedMs, long loadTimeMs) {
        this.domLoadedMs = domLoadedMs;
        this.loadTimeMs = loadTimeMs;
    }

    public void setJsHeapMb(String jsHeapMb) { this.jsHeapMb = jsHeapMb; }
    public void setIteration(int iteration) { this.iteration = iteration; }
    public void setCurrentUrl(String currentUrl) { this.currentUrl = currentUrl != null ? currentUrl : ""; }
    public void setFallbackResourceCount(int count) { this.fallbackResourceCount = Math.max(0, count); }

    public void incrementResourceType(String type) {
        String key = (type != null && !type.isEmpty()) ? type.toLowerCase() : "other";
        resourceCounts.merge(key, 1, Integer::sum);
    }

    public int getTotalResourceCount() {
        int tracked = resourceCounts.values().stream().mapToInt(Integer::intValue).sum();
        return tracked > 0 ? tracked : fallbackResourceCount;
    }
}