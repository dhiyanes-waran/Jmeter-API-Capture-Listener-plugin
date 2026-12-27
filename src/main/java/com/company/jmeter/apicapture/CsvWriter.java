package com.company.jmeter.apicapture;

import org.apache.jmeter.samplers.SampleResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.List;

public class CsvWriter {

    private static final Logger log = LoggerFactory.getLogger(CsvWriter.class);
    private static final Object FILE_LOCK = new Object();

    static final String[] HEADERS = {
            "Transaction", "DOM Loaded (ms)", "Load Time (ms)",
            "Is API", "Resource Type", "Method", "API URL", "Status",
            "Duration (ms)", "Success", "Iteration", "JS Heap (MB)",
            "Resources", "Current URL"
    };
    private static final String HEADER = String.join(",", HEADERS);

    public static void writeRequests(String filePath, PageMetrics pageMetrics, List<RequestInfo> requests) {
        writeRequests(filePath, pageMetrics, requests, null);
    }

    public static void writeRequests(String filePath, PageMetrics pageMetrics, List<RequestInfo> requests, SampleResult fallbackSample) {
        boolean hasRequests = requests != null && !requests.isEmpty();
        if (filePath == null || filePath.trim().isEmpty() || (!hasRequests && fallbackSample == null)) {
            return;
        }

        File file = new File(filePath.trim());
        if (file.getParentFile() != null) {
            file.getParentFile().mkdirs();
        }

        String txName = pageMetrics != null ? pageMetrics.getTransactionName() : "";
        int iteration = pageMetrics != null ? pageMetrics.getIteration() : 1;
        long domLoaded = pageMetrics != null ? pageMetrics.getDomLoadedMs() : 0L;
        long loadTime = pageMetrics != null ? pageMetrics.getLoadTimeMs() : 0L;
        String jsHeap = pageMetrics != null ? pageMetrics.getJsHeapMb() : "0.00";
        int totalResources = pageMetrics != null ? pageMetrics.getTotalResourceCount() : 0;
        String currentUrl = pageMetrics != null ? pageMetrics.getCurrentUrl() : "";

        synchronized (FILE_LOCK) {
            boolean append = true;
            boolean writeHeader = !file.exists() || file.length() == 0;
            if (!writeHeader) {
                try (BufferedReader br = new BufferedReader(new FileReader(file))) {
                    String firstLine = br.readLine();
                    if (firstLine == null || !firstLine.startsWith("Transaction,")) {
                        // Replace leftover JMeter JTL/mismatched header so Excel columns always align
                        append = false;
                        writeHeader = true;
                    }
                } catch (IOException ignored) {}
            }
            try (PrintWriter out = new PrintWriter(new FileWriter(file, append))) {
                if (writeHeader) {
                    out.println(HEADER);
                }

                if (hasRequests) {
                    for (RequestInfo req : requests) {
                        String rowTx = (req.getTransaction() != null && !req.getTransaction().isEmpty())
                                ? req.getTransaction() : txName;
                        int status = req.getStatus();
                        boolean success = !req.isFailed() && status > 0 && status < 400;
                        String isApi = req.isApi() ? "API" : "ASSET";
                        String resType = (req.getResourceType() != null && !req.getResourceType().isEmpty())
                                ? req.getResourceType() : "other";

                        out.println(formatRow(
                                rowTx, domLoaded, loadTime, isApi, resType,
                                req.getMethod(), req.getUrl(), String.valueOf(status),
                                req.getDurationMs(), success ? "PASS" : "FAIL",
                                iteration, jsHeap, totalResources, currentUrl
                        ));
                    }
                } else {
                    String rowTx = (txName != null && !txName.isEmpty()) ? txName : fallbackSample.getSampleLabel();
                    String method = (fallbackSample.getResponseMessage() != null && !fallbackSample.getResponseMessage().isEmpty())
                            ? fallbackSample.getResponseMessage() : "TX";
                    String url = (fallbackSample.getUrlAsString() != null && !fallbackSample.getUrlAsString().isEmpty())
                            ? fallbackSample.getUrlAsString()
                            : (!currentUrl.isEmpty() ? currentUrl : rowTx);
                    String status = fallbackSample.getResponseCode() != null ? fallbackSample.getResponseCode() : "";
                    String success = fallbackSample.isSuccessful() ? "PASS" : "FAIL";

                    out.println(formatRow(
                            rowTx, domLoaded, loadTime, "TX", "document",
                            method, url, status, fallbackSample.getTime(), success,
                            iteration, jsHeap, totalResources, currentUrl
                    ));
                }
            } catch (IOException e) {
                log.error("Failed to write API metrics CSV to {}", filePath, e);
            }
        }
    }

    static String formatRow(String tx, long domLoaded, long loadTime, String isApi, String resourceType,
                            String method, String url, String status, long duration, String success,
                            int iteration, String jsHeap, int totalResources, String currentUrl) {
        return String.join(",",
                escapeCsv(tx),
                String.valueOf(domLoaded),
                String.valueOf(loadTime),
                escapeCsv(isApi),
                escapeCsv(resourceType),
                escapeCsv(method),
                escapeCsv(url),
                escapeCsv(status),
                String.valueOf(duration),
                escapeCsv(success),
                String.valueOf(iteration),
                escapeCsv(jsHeap),
                String.valueOf(totalResources),
                escapeCsv(currentUrl)
        );
    }

    static String escapeCsv(String value) {
        if (value == null) {
            return "\"\"";
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }
}