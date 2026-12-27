package com.company.jmeter.apicapture;

import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.threads.JMeterContext;
import org.apache.jmeter.threads.JMeterVariables;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public class ApiCapturePlugin implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ApiCapturePlugin.class);

    private final CdpClient cdpClient;
    private final RequestTracker tracker;
    private Object webDriver;
    private final String cdpUrl;

    private volatile String activeTxName;
    private String csvOutputPath = null;

    public ApiCapturePlugin(String cdpWebSocketUrl) throws Exception {
        this.cdpUrl = cdpWebSocketUrl;
        this.tracker = new RequestTracker();
        this.cdpClient = new CdpClient(new URI(cdpWebSocketUrl), tracker);
        if (!this.cdpClient.connectBlocking(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Timed out connecting to CDP WebSocket: " + cdpWebSocketUrl);
        }
        this.cdpClient.awaitNetworkEnable(5000L);
    }

    @SuppressWarnings("unchecked")
    public static String extractCdpUrl(Object webDriver) {
        if (webDriver == null) return null;
        try {
            Object caps = invokePublicMethod(webDriver, "getCapabilities",
                    "org.openqa.selenium.HasCapabilities");
            if (caps == null) return null;
            Object capMapObj = invokePublicMethod(caps, "asMap",
                    "org.openqa.selenium.Capabilities");
            if (!(capMapObj instanceof Map)) return null;
            Map<String, Object> capMap = (Map<String, Object>) capMapObj;
            Object cdpObj = capMap.get("se:cdp");
            return cdpObj != null ? cdpObj.toString() : null;
        } catch (Exception e) {
            log.debug("Could not extract se:cdp capability: {}", e.getMessage());
            return null;
        }
    }

    private static Object invokePublicMethod(Object target, String methodName, String preferredInterface,
                                             Class<?>[] paramTypes, Object... args) throws Exception {
        Class<?> targetClass = target.getClass();
        if (preferredInterface != null) {
            try {
                Class<?> iface = Class.forName(preferredInterface, false, targetClass.getClassLoader());
                if (iface.isInstance(target)) {
                    Method m = iface.getMethod(methodName, paramTypes);
                    return m.invoke(target, args);
                }
            } catch (Exception ignored) {}
        }

        if (Modifier.isPublic(targetClass.getModifiers())) {
            Method m = targetClass.getMethod(methodName, paramTypes);
            return m.invoke(target, args);
        }

        // Fall back to searching public interfaces / superclasses if concrete class is package-private
        for (Class<?> iface : targetClass.getInterfaces()) {
            if (Modifier.isPublic(iface.getModifiers())) {
                try {
                    Method m = iface.getMethod(methodName, paramTypes);
                    return m.invoke(target, args);
                } catch (NoSuchMethodException ignored) {}
            }
        }
        Class<?> sup = targetClass.getSuperclass();
        while (sup != null) {
            if (Modifier.isPublic(sup.getModifiers())) {
                try {
                    Method m = sup.getMethod(methodName, paramTypes);
                    return m.invoke(target, args);
                } catch (NoSuchMethodException ignored) {}
            }
            sup = sup.getSuperclass();
        }
        Method m = targetClass.getMethod(methodName, paramTypes);
        return m.invoke(target, args);
    }

    private static Object invokePublicMethod(Object target, String methodName, String preferredInterface) throws Exception {
        return invokePublicMethod(target, methodName, preferredInterface, new Class<?>[0]);
    }

    public static ApiCapturePlugin fromBrowser(Object webDriver) throws Exception {
        String cdpUrl = extractCdpUrl(webDriver);
        if (cdpUrl == null) {
            throw new IllegalStateException("se:cdp capability not found. Ensure Chrome/Edge with Selenium 4+ is used.");
        }
        ApiCapturePlugin plugin = new ApiCapturePlugin(cdpUrl);
        plugin.webDriver = webDriver;
        return plugin;
    }

    public boolean isConnectedTo(Object candidateDriver) {
        return candidateDriver != null && this.webDriver == candidateDriver && cdpClient.isOpen();
    }

    public String getActiveTransactionName() {
        return activeTxName;
    }

    public void setCsvOutputPath(String csvOutputPath) {
        this.csvOutputPath = csvOutputPath;
    }

    public void setOnlyCaptureXHRAndFetch(boolean onlyApi) {
        tracker.setOnlyCaptureXHRAndFetch(onlyApi);
    }

    public void setCustomHostPathFilter(String filter) {
        tracker.setCustomHostPathFilter(filter);
    }

    public void startTransaction(String transactionName) {
        this.activeTxName = transactionName;

        String guiFilter = System.getProperty("apicapture.gui.filter", "").trim();
        tracker.setCustomHostPathFilter(guiFilter.isEmpty() ? null : guiFilter);

        String guiFilePath = System.getProperty("apicapture.gui.filepath", "").trim();
        if (!guiFilePath.isEmpty()) {
            String lower = guiFilePath.toLowerCase();
            if (lower.endsWith(".csv")) {
                this.csvOutputPath = guiFilePath;
            } else if (lower.endsWith(".jtl")) {
                this.csvOutputPath = guiFilePath.substring(0, guiFilePath.length() - 4) + ".csv";
            } else {
                this.csvOutputPath = guiFilePath + ".csv";
            }
        } else if (System.getProperty("apicapture.gui.filepath") != null) {
            this.csvOutputPath = null;
        }

        tracker.startTransaction(transactionName);
    }

    private long resolveGuiSettleWaitMs(long fallbackMs) {
        String prop = System.getProperty("apicapture.gui.settleMs", "").trim();
        if (!prop.isEmpty()) {
            try {
                return Math.max(0L, Long.parseLong(prop));
            } catch (NumberFormatException ignored) {}
        }
        return fallbackMs;
    }

    public List<RequestInfo> stopTransaction() {
        return stopTransaction(resolveGuiSettleWaitMs(2000L), null, null, null);
    }

    public List<RequestInfo> stopTransaction(long maxWaitMs) {
        return stopTransaction(maxWaitMs, null, null, null);
    }

    public List<RequestInfo> stopTransaction(SampleResult parentSample) {
        return stopTransaction(resolveGuiSettleWaitMs(2000L), parentSample, null, null);
    }

    public List<RequestInfo> stopTransaction(long maxWaitMs, SampleResult parentSample) {
        return stopTransaction(maxWaitMs, parentSample, null, null);
    }

    public List<RequestInfo> stopTransaction(SampleResult parentSample, Object wdsVars, Object wdsCtx) {
        return stopTransaction(resolveGuiSettleWaitMs(2000L), parentSample, wdsVars, wdsCtx);
    }

    public List<RequestInfo> stopTransaction(long maxWaitMs, SampleResult parentSample, Object wdsVars, Object wdsCtx) {
        waitForNetworkSettle(maxWaitMs);

        String txName = this.activeTxName;
        PageMetrics pm = (txName != null) ? tracker.getPageMetrics(txName) : null;

        if (pm != null) {
            pm.setIteration(extractIteration(wdsCtx));
            if (webDriver != null) {
                fetchBrowserTelemetry(pm);
            }
        }

        List<RequestInfo> results = tracker.stopTransaction();
        if (txName != null) {
            printTransactionReport(txName, pm, results);
            CsvWriter.writeRequests(csvOutputPath, pm, results, parentSample);
            populateJMeterVariables(wdsVars, pm, results);
            if (parentSample != null) {
                attachToJMeterSampleResult(parentSample, txName, pm, results);
            }
        }
        this.activeTxName = null;
        return results;
    }

    private void waitForNetworkSettle(long maxWaitMs) {
        if (maxWaitMs <= 0 || tracker.getPendingRequestCount() == 0) {
            return;
        }
        long deadline = System.currentTimeMillis() + maxWaitMs;
        int quietChecks = 0;

        try {
            while (System.currentTimeMillis() < deadline) {
                if (tracker.getPendingRequestCount() == 0) {
                    quietChecks++;
                    if (quietChecks >= 2) {
                        break;
                    }
                } else {
                    quietChecks = 0;
                }
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    break;
                }
                Thread.sleep(Math.min(50L, remaining));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @SuppressWarnings("unchecked")
    private void fetchBrowserTelemetry(PageMetrics pm) {
        String driverCurrentUrl = null;
        try {
            Object rawUrl = invokePublicMethod(webDriver, "getCurrentUrl", "org.openqa.selenium.WebDriver");
            if (rawUrl != null) {
                String s = String.valueOf(rawUrl).trim();
                if (!s.isEmpty()) {
                    driverCurrentUrl = s;
                    pm.setCurrentUrl(s);
                }
            }
        } catch (Exception e) {
            log.debug("Could not read WebDriver.getCurrentUrl(): {}", e.getMessage());
        }

        try {
            String js = "var nav = window.performance.getEntriesByType('navigation')[0];" +
                        "var dcl = nav ? Math.round(nav.domContentLoadedEventEnd - nav.startTime) : 0;" +
                        "var load = nav ? Math.round(nav.loadEventEnd - nav.startTime) : 0;" +
                        "var heap = (window.performance.memory && window.performance.memory.usedJSHeapSize) " +
                        "  ? (window.performance.memory.usedJSHeapSize / 1048576).toFixed(2) : '0.00';" +
                        "var resCount = window.performance.getEntriesByType('resource').length;" +
                        "return { domLoaded: dcl, loadTime: load, heap: heap, resCount: resCount, url: window.location.href };";
            Object res = invokePublicMethod(
                    webDriver,
                    "executeScript",
                    "org.openqa.selenium.JavascriptExecutor",
                    new Class<?>[]{String.class, Object[].class},
                    js,
                    new Object[0]
            );
            if (res instanceof Map) {
                Map<String, Object> map = (Map<String, Object>) res;
                long dom = map.get("domLoaded") instanceof Number ? ((Number) map.get("domLoaded")).longValue() : 0L;
                long load = map.get("loadTime") instanceof Number ? ((Number) map.get("loadTime")).longValue() : 0L;
                if (dom > 0 || load > 0) {
                    pm.setNavigationTimings(Math.max(0L, dom), Math.max(0L, load));
                }
                if (map.get("heap") != null) {
                    pm.setJsHeapMb(String.valueOf(map.get("heap")));
                }
                if (map.get("resCount") instanceof Number) {
                    pm.setFallbackResourceCount(((Number) map.get("resCount")).intValue());
                }
                if (driverCurrentUrl == null && map.get("url") != null) {
                    pm.setCurrentUrl(String.valueOf(map.get("url")));
                }
            }
        } catch (Exception e) {
            log.debug("Could not read browser telemetry via JS: {}", e.getMessage());
        }
    }

    private int extractIteration(Object wdsCtx) {
        if (wdsCtx == null) return 1;
        if (wdsCtx instanceof JMeterContext) {
            JMeterVariables vars = ((JMeterContext) wdsCtx).getVariables();
            return vars != null ? vars.getIteration() : 1;
        }
        try {
            Object iter = wdsCtx.getClass().getMethod("getIteration").invoke(wdsCtx);
            if (iter instanceof Number) return ((Number) iter).intValue();
        } catch (Exception ignored) {}
        try {
            Object vars = wdsCtx.getClass().getMethod("getVariables").invoke(wdsCtx);
            Object iter = vars.getClass().getMethod("getIteration").invoke(vars);
            if (iter instanceof Number) return ((Number) iter).intValue();
        } catch (Exception ignored) {}
        return 1;
    }

    private void populateJMeterVariables(Object wdsVars, PageMetrics pm, List<RequestInfo> results) {
        if (wdsVars == null || pm == null) return;
        if (wdsVars instanceof JMeterVariables) {
            JMeterVariables vars = (JMeterVariables) wdsVars;
            vars.put("DCL_MS", String.valueOf(pm.getDomLoadedMs()));
            vars.put("LOAD_MS", String.valueOf(pm.getLoadTimeMs()));
            vars.put("JS_HEAP_MB", pm.getJsHeapMb());
            vars.put("RESOURCE_COUNT", String.valueOf(pm.getTotalResourceCount()));
            vars.put("API_COUNT", String.valueOf(results.size()));
            return;
        }
        try {
            Method putMethod = wdsVars.getClass().getMethod("put", String.class, String.class);
            putMethod.invoke(wdsVars, "DCL_MS", String.valueOf(pm.getDomLoadedMs()));
            putMethod.invoke(wdsVars, "LOAD_MS", String.valueOf(pm.getLoadTimeMs()));
            putMethod.invoke(wdsVars, "JS_HEAP_MB", pm.getJsHeapMb());
            putMethod.invoke(wdsVars, "RESOURCE_COUNT", String.valueOf(pm.getTotalResourceCount()));
            putMethod.invoke(wdsVars, "API_COUNT", String.valueOf(results.size()));
        } catch (Exception e) {
            log.debug("Could not populate JMeter variables: {}", e.getMessage());
        }
    }

    private void attachToJMeterSampleResult(SampleResult parent, String txName, PageMetrics pm, List<RequestInfo> results) {
        long domLoaded = pm != null ? pm.getDomLoadedMs() : 0L;
        long loadTime = pm != null ? pm.getLoadTimeMs() : 0L;
        int iteration = pm != null ? pm.getIteration() : 1;
        String jsHeap = pm != null ? pm.getJsHeapMb() : "0.00";
        int totalResources = pm != null ? pm.getTotalResourceCount() : 0;
        String currentUrl = pm != null ? pm.getCurrentUrl() : "";

        String headerBlock = "X-Transaction: " + txName +
                "\nX-DOMLoaded: " + domLoaded +
                "\nX-LoadTime: " + loadTime +
                "\nX-Iteration: " + iteration +
                "\nX-JSHeap: " + jsHeap +
                "\nX-TotalResources: " + totalResources +
                "\nX-CurrentURL: " + currentUrl;

        parent.setResponseHeaders(headerBlock +
                "\nX-ResourceType: document" +
                "\nX-IsAPI: TX");
        if ((parent.getUrlAsString() == null || parent.getUrlAsString().isEmpty()) && !currentUrl.isEmpty()) {
            try {
                parent.setURL(new URI(currentUrl).toURL());
            } catch (Exception ignored) {}
        }

        for (RequestInfo r : results) {
            int status = r.getStatus();
            boolean success = !r.isFailed() && status > 0 && status < 400;
            String resType = (r.getResourceType() != null && !r.getResourceType().isEmpty())
                    ? r.getResourceType() : "other";

            SampleResult sub = SampleResult.createTestSample(Math.max(1L, r.getDurationMs()));
            sub.setSampleLabel(r.getMethod() + " " + r.getUrl());
            sub.setResponseCode(String.valueOf(status));
            sub.setResponseMessage(r.getMethod());
            sub.setResponseHeaders(headerBlock +
                    "\nX-Method: " + r.getMethod() +
                    "\nX-ResourceType: " + resType +
                    "\nX-IsAPI: " + (r.isApi() ? "API" : "ASSET"));
            sub.setSuccessful(success);
            try {
                sub.setURL(new URI(r.getUrl()).toURL());
            } catch (Exception ignored) {}
            sub.setResponseData(
                    "Method: " + r.getMethod() + "\nURL: " + r.getUrl() + "\nStatus: " + status +
                    "\nDuration: " + r.getDurationMs() + " ms\nJS Heap: " + jsHeap + " MB",
                    "UTF-8"
            );
            parent.addSubResult(sub, false);
        }
    }

    private void printTransactionReport(String txName, PageMetrics pm, List<RequestInfo> results) {
        log.info("=== [ApiCapturePlugin] Transaction: {} | Captured: {} | DCL: {} ms | Load: {} ms | Heap: {} MB | Resources: {} ===",
                txName,
                results.size(),
                pm != null ? pm.getDomLoadedMs() : 0,
                pm != null ? pm.getLoadTimeMs() : 0,
                pm != null ? pm.getJsHeapMb() : "0.00",
                pm != null ? pm.getTotalResourceCount() : 0);
    }

    @Override
    public void close() {
        try {
            if (cdpClient != null) {
                cdpClient.close();
            }
        } catch (Exception e) {
            log.debug("Error closing CdpClient: {}", e.getMessage());
        }
    }
}