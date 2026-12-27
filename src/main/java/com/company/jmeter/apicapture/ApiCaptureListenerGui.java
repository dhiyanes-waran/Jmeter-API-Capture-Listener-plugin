package com.company.jmeter.apicapture;

import org.apache.jmeter.config.ConfigTestElement;
import org.apache.jmeter.control.Controller;
import org.apache.jmeter.control.TransactionController;
import org.apache.jmeter.gui.util.FilePanel;
import org.apache.jmeter.reporters.ResultCollector;
import org.apache.jmeter.samplers.SampleEvent;
import org.apache.jmeter.samplers.SampleMonitor;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.samplers.Sampler;
import org.apache.jmeter.testelement.TestElement;
import org.apache.jmeter.testelement.ThreadListener;
import org.apache.jmeter.threads.FindTestElementsUpToRootTraverser;
import org.apache.jmeter.threads.JMeterContext;
import org.apache.jmeter.threads.JMeterContextService;
import org.apache.jmeter.threads.JMeterThread;
import org.apache.jmeter.threads.JMeterVariables;
import org.apache.jmeter.threads.SamplePackage;
import org.apache.jmeter.visualizers.gui.AbstractVisualizer;
import org.apache.jorphan.collections.ListedHashTree;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.*;
import javax.swing.border.TitledBorder;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

public class ApiCaptureListenerGui extends AbstractVisualizer {

    private static final long serialVersionUID = 1L;
    private static final Logger log = LoggerFactory.getLogger(ApiCaptureListenerGui.class);

    private static final String PROP_API_FILTER = "ApiCaptureListener.apiFilter";
    private static final String PROP_TX_FILTER = "ApiCaptureListener.txFilter";
    private static final String PROP_USE_REGEX = "ApiCaptureListener.useRegex";
    private static final String PROP_SETTLE_MS = "ApiCaptureListener.settleMs";
    private static final String PROP_LIMIT_500 = "ApiCaptureListener.limit500";
    private static final int MAX_FIFO_ROWS = 500;
    private static final int FLUSH_INTERVAL_MS = 200;

    private static final String[] COLUMNS = CsvWriter.HEADERS;

    private final FifoTableModel tableModel = new FifoTableModel();
    private final Deque<RowRecord> allRecords = new ArrayDeque<>();
    private final ConcurrentLinkedQueue<RowRecord> pendingQueue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private javax.swing.Timer flushTimer;

    // O(1) incremental summary counters for the visible window and total captured rows
    private long totalCapturedCount = 0L;
    private int visibleCount = 0;
    private long visibleTotalDuration = 0L;
    private int visibleErrors = 0;
    private final Deque<Long> maxDurationDeque = new ArrayDeque<>();

    // Cached compiled filter state to avoid recompiling regexes per row
    private String cachedTxFilter = "";
    private String cachedApiFilter = "";
    private boolean cachedUseRegex = false;
    private Pattern cachedTxPattern = null;
    private Pattern cachedApiPattern = null;
    private String[] cachedApiTokens = new String[0];

    private JTextField apiFilterField;
    private JTextField txFilterField;
    private JTextField settleWaitField;
    private JCheckBox regexCheckBox;
    private JCheckBox fifoLimitCheckBox;
    private JLabel summaryLabel;

    /**
     * Custom ResultCollector that implements SampleMonitor so JMeterThread invokes
     * sampleStarting(Sampler) right before each sampler executes, discovering the active
     * WebDriver on Java 8 through Java 17+ without requiring any Groovy script setup.
     */
    public static class AutoCaptureResultCollector extends ResultCollector implements SampleMonitor, ThreadListener {
        private static final long serialVersionUID = 1L;
        private static final Map<String, ApiCapturePlugin> THREAD_PLUGINS = new ConcurrentHashMap<>();
        private static final Map<Sampler, TransactionController> SAMPLER_TX_CONTROLLER_CACHE =
                Collections.synchronizedMap(new IdentityHashMap<>());
        private static final TransactionController NO_TX_CONTROLLER = new TransactionController();
        private static final Map<String, Boolean> THREAD_IN_TX_CONTROLLER = new ConcurrentHashMap<>();
        private static final Set<String> SAFE_DRIVER_GETTERS = new HashSet<>(Arrays.asList(
                "getWebDriver", "getBrowser", "getThreadBrowser", "getDriver"
        ));
        private static final String[] WEBDRIVER_CONFIG_CLASSES = {
                "com.googlecode.jmeter.plugins.webdriver.config.WebDriverConfig",
                "com.googlecode.jmeter.plugins.webdriver.config.ChromeDriverConfig",
                "com.googlecode.jmeter.plugins.webdriver.config.EdgeDriverConfig"
        };

        private boolean isCustomCsvFilename() {
            String filename = getFilename();
            return filename != null && filename.trim().toLowerCase().endsWith(".csv");
        }

        @Override
        public void testStarted(String host) {
            if (!isCustomCsvFilename()) {
                super.testStarted(host);
            }
            SAMPLER_TX_CONTROLLER_CACHE.clear();
            THREAD_IN_TX_CONTROLLER.clear();
            syncTestElementPropertiesIfUnset();
        }

        @Override
        public void sampleStarting(Sampler sampler) {
            beginCapture(sampler, null);
        }

        @Override
        public void sampleEnded(Sampler sampler) {
            // Stop and attachment happen in sampleOccurred(SampleEvent) where SampleResult is available.
        }

        @Override
        public void sampleStarted(SampleEvent e) {
            super.sampleStarted(e);
            beginCapture(null, e);
        }

        private void beginCapture(Sampler sampler, SampleEvent e) {
            try {
                syncTestElementPropertiesIfUnset();
                JMeterContext ctx = JMeterContextService.getContext();
                Sampler effectiveSampler = sampler != null ? sampler : (ctx != null ? ctx.getCurrentSampler() : null);
                if (isNonBrowserSampler(effectiveSampler)) {
                    return;
                }

                Object browser = findActiveWebDriver(ctx, effectiveSampler);
                if (browser == null) {
                    if (isWebDriverSampler(effectiveSampler)) {
                        log.warn("AutoCapture: No active WebDriver found for WebDriverSampler [{}] on thread [{}].",
                                effectiveSampler.getName(), Thread.currentThread().getName());
                    } else {
                        log.debug("AutoCapture: No WebDriver found on current sampler/thread.");
                    }
                    return;
                }

                String threadName = Thread.currentThread().getName();
                ApiCapturePlugin plugin = THREAD_PLUGINS.get(threadName);

                if (plugin == null || !plugin.isConnectedTo(browser)) {
                    if (plugin != null) {
                        plugin.close();
                    }
                    plugin = ApiCapturePlugin.fromBrowser(browser);
                    THREAD_PLUGINS.put(threadName, plugin);
                }

                TransactionController txCtrl = resolveEnclosingTransactionController(ctx, effectiveSampler);
                String txName;
                if (e != null && e.getResult() != null && e.getResult().getSampleLabel() != null
                        && !e.getResult().getSampleLabel().isEmpty()) {
                    txName = e.getResult().getSampleLabel();
                } else if (txCtrl != null && txCtrl.getName() != null && !txCtrl.getName().trim().isEmpty()) {
                    txName = txCtrl.getName().trim();
                } else if (effectiveSampler != null && effectiveSampler.getName() != null
                        && !effectiveSampler.getName().trim().isEmpty()) {
                    txName = effectiveSampler.getName().trim();
                } else {
                    txName = "WebDriver_Transaction";
                }

                boolean inTxParentSample = txCtrl != null && txCtrl.isGenerateParentSample();
                THREAD_IN_TX_CONTROLLER.put(threadName, inTxParentSample);

                // If multiple samplers share one TransactionController (Generate parent sample = true),
                // keep accumulating until the TransactionController's sampleOccurred fires.
                if (inTxParentSample && txName.equals(plugin.getActiveTransactionName())) {
                    return;
                }

                plugin.startTransaction(txName);
                log.info("AutoCapture: Started CDP tracking for [{}]", txName);
            } catch (Exception ex) {
                log.warn("AutoCapture sampleStarting failed: {}", ex.getMessage(), ex);
            }
        }

        private TransactionController resolveEnclosingTransactionController(JMeterContext ctx, Sampler sampler) {
            if (sampler == null) return null;
            TransactionController cached = SAMPLER_TX_CONTROLLER_CACHE.get(sampler);
            if (cached != null) {
                return cached == NO_TX_CONTROLLER ? null : cached;
            }
            TransactionController found = null;
            try {
                JMeterThread thread = ctx != null ? ctx.getThread() : null;
                ListedHashTree testTree = thread != null ? thread.getTestTree() : null;
                if (testTree != null) {
                    FindTestElementsUpToRootTraverser traverser = new FindTestElementsUpToRootTraverser(sampler);
                    testTree.traverse(traverser);
                    List<Controller> controllers = traverser.getControllersToRoot();
                    if (controllers != null) {
                        for (Controller c : controllers) {
                            if (c instanceof TransactionController) {
                                found = (TransactionController) c;
                                break;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("Could not resolve enclosing TransactionController: {}", e.getMessage());
            }
            SAMPLER_TX_CONTROLLER_CACHE.put(sampler, found != null ? found : NO_TX_CONTROLLER);
            return found;
        }

        @Override
        public void sampleOccurred(SampleEvent e) {
            String threadName = Thread.currentThread().getName();
            THREAD_IN_TX_CONTROLLER.remove(threadName);
            try {
                ApiCapturePlugin plugin = THREAD_PLUGINS.get(threadName);
                if (plugin != null && e != null && e.getResult() != null) {
                    JMeterContext ctx = JMeterContextService.getContext();
                    JMeterVariables vars = ctx != null ? ctx.getVariables() : null;
                    plugin.stopTransaction(e.getResult(), vars, ctx);
                }
            } catch (Exception ex) {
                log.warn("AutoCapture sampleOccurred failed: {}", ex.getMessage(), ex);
            }

            // Avoid corrupting the structured CSV when the user sets a .csv Filename on the Listener
            if (isCustomCsvFilename()) {
                if (e != null && e.getResult() != null && isSampleWanted(e.getResult().isSuccessful())) {
                    sendToVisualizer(e.getResult());
                }
            } else {
                super.sampleOccurred(e);
            }
        }

        @Override
        public void threadStarted() {
            // Pre-connect CDP when WebDriverConfig initialized before us so first transaction incurs no handshake delay
            try {
                syncTestElementPropertiesIfUnset();
                JMeterContext ctx = JMeterContextService.getContext();
                Object browser = findActiveWebDriver(ctx, null);
                if (browser != null) {
                    String threadName = Thread.currentThread().getName();
                    ApiCapturePlugin existing = THREAD_PLUGINS.get(threadName);
                    if (existing == null || !existing.isConnectedTo(browser)) {
                        if (existing != null) existing.close();
                        THREAD_PLUGINS.put(threadName, ApiCapturePlugin.fromBrowser(browser));
                    }
                }
            } catch (Exception ignored) {}
        }

        @Override
        public void threadFinished() {
            String threadName = Thread.currentThread().getName();
            THREAD_IN_TX_CONTROLLER.remove(threadName);
            ApiCapturePlugin plugin = THREAD_PLUGINS.remove(threadName);
            if (plugin != null) {
                plugin.close();
            }
        }

        @Override
        public void testEnded(String host) {
            for (ApiCapturePlugin p : THREAD_PLUGINS.values()) {
                p.close();
            }
            THREAD_PLUGINS.clear();
            THREAD_IN_TX_CONTROLLER.clear();
            SAMPLER_TX_CONTROLLER_CACHE.clear();
            if (!isCustomCsvFilename()) {
                super.testEnded(host);
            }
        }

        private void syncTestElementPropertiesIfUnset() {
            if (System.getProperty("apicapture.gui.settleMs") == null) {
                String settle = getPropertyAsString(PROP_SETTLE_MS, "").trim();
                if (!settle.isEmpty()) {
                    System.setProperty("apicapture.gui.settleMs", settle);
                }
            }
            if (System.getProperty("apicapture.gui.filter") == null) {
                String filter = getPropertyAsString(PROP_API_FILTER, "").trim();
                if (!filter.isEmpty()) {
                    System.setProperty("apicapture.gui.filter", filter);
                }
            }
            if (System.getProperty("apicapture.gui.filepath") == null) {
                String filename = getFilename();
                System.setProperty("apicapture.gui.filepath", filename != null ? filename.trim() : "");
            }
        }

        private boolean isWebDriverSampler(Sampler sampler) {
            return sampler != null && sampler.getClass().getName().contains("WebDriverSampler");
        }

        private boolean isNonBrowserSampler(Sampler sampler) {
            if (sampler == null) return false;
            Class<?> cls = sampler.getClass();
            while (cls != null) {
                String name = cls.getName();
                if ("org.apache.jmeter.sampler.DebugSampler".equals(name)
                        || "org.apache.jmeter.sampler.TestAction".equals(name)
                        || "org.apache.jmeter.protocol.http.sampler.HTTPSamplerBase".equals(name)) {
                    return true;
                }
                cls = cls.getSuperclass();
            }
            return false;
        }

        private Object findActiveWebDriver(JMeterContext ctx, Sampler activeSampler) {
            Thread currentThread = Thread.currentThread();
            String threadName = currentThread.getName();
            Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());

            Sampler sampler = activeSampler != null ? activeSampler : (ctx != null ? ctx.getCurrentSampler() : null);

            // 1. Check JMeterVariables and active SamplePackage configs (JMeterThread.pack)
            JMeterVariables vars = ctx != null ? ctx.getVariables() : null;
            if (vars != null) {
                Object driver = extractDriverFromCandidate(vars.getObject("WDS.browser"), threadName, currentThread);
                if (driver != null) return driver;

                driver = extractDriverFromCandidate(vars.getObject("WebDriver.Browser"), threadName, currentThread);
                if (driver != null) return driver;

                for (Map.Entry<String, Object> entry : vars.entrySet()) {
                    if ("JMeterThread.pack".equals(entry.getKey())) continue;
                    driver = extractDriverFromCandidate(entry.getValue(), threadName, currentThread);
                    if (driver != null) return driver;
                }

                Object packObj = vars.getObject("JMeterThread.pack");
                if (packObj instanceof SamplePackage) {
                    List<ConfigTestElement> configs = ((SamplePackage) packObj).getConfigs();
                    if (configs != null) {
                        for (ConfigTestElement cfg : configs) {
                            if (cfg != null && isWebDriverRelatedClass(cfg.getClass())) {
                                driver = inspectObjectForWebDriver(cfg, threadName, currentThread, visited, 0);
                                if (driver != null) return driver;
                            }
                        }
                    }
                }
            }

            // 2. Check JMeterContext samplerContext map
            if (ctx != null && ctx.getSamplerContext() != null) {
                for (Object val : ctx.getSamplerContext().values()) {
                    Object driver = extractDriverFromCandidate(val, threadName, currentThread);
                    if (driver != null) return driver;
                }
            }

            // 3. Inspect active Sampler (safe getters + fields, never touching java.* modules)
            if (sampler != null) {
                Object driver = inspectObjectForWebDriver(sampler, threadName, currentThread, visited, 0);
                if (driver != null) return driver;
            }

            // 4. Inspect WebDriverConfig static ThreadLocal / Map fields across classloaders
            List<ClassLoader> loaders = new ArrayList<>();
            if (sampler != null) loaders.add(sampler.getClass().getClassLoader());
            if (currentThread.getContextClassLoader() != null) loaders.add(currentThread.getContextClassLoader());
            loaders.add(AutoCaptureResultCollector.class.getClassLoader());

            Set<Class<?>> checkedClasses = new HashSet<>();
            for (ClassLoader cl : loaders) {
                if (cl == null) continue;
                for (String className : WEBDRIVER_CONFIG_CLASSES) {
                    try {
                        Class<?> cfgClass = Class.forName(className, false, cl);
                        if (checkedClasses.add(cfgClass)) {
                            Object driver = inspectClassStaticForWebDriver(cfgClass, threadName, currentThread);
                            if (driver != null) return driver;
                        }
                    } catch (Throwable ignored) {}
                }
            }

            return null;
        }

        private boolean isWebDriverRelatedClass(Class<?> cls) {
            while (cls != null && !isJdkInternalClass(cls)) {
                String name = cls.getName();
                if (name.contains("WebDriver") || name.contains("DriverConfig")
                        || name.contains("ChromeDriver") || name.contains("EdgeDriver")
                        || name.contains("FirefoxDriver")) {
                    return true;
                }
                cls = cls.getSuperclass();
            }
            return false;
        }

        private Object inspectObjectForWebDriver(Object target, String threadName, Thread currentThread,
                                                 Set<Object> visited, int depth) {
            if (target == null || depth > 2 || isJdkInternalClass(target.getClass()) || !visited.add(target)) {
                return null;
            }

            Object direct = extractDriverFromCandidate(target, threadName, currentThread);
            if (direct != null) return direct;

            // Safe read-only zero-arg getters first (never invoke factory methods like createBrowser)
            for (String getter : SAFE_DRIVER_GETTERS) {
                Object val = invokeSafeZeroArgMethod(target.getClass(), target, getter);
                Object driver = extractDriverFromCandidate(val, threadName, currentThread);
                if (driver != null) return driver;
            }

            // Inspect instance & static fields along non-JDK hierarchy
            Class<?> cls = target.getClass();
            while (cls != null && !isJdkInternalClass(cls)) {
                Object driver = inspectDeclaredFields(cls, target, threadName, currentThread, visited, depth);
                if (driver != null) return driver;
                cls = cls.getSuperclass();
            }
            return null;
        }

        private Object inspectClassStaticForWebDriver(Class<?> cfgClass, String threadName, Thread currentThread) {
            Class<?> cls = cfgClass;
            while (cls != null && !isJdkInternalClass(cls)) {
                for (String getter : SAFE_DRIVER_GETTERS) {
                    Object val = invokeSafeZeroArgMethod(cls, null, getter);
                    Object driver = extractDriverFromCandidate(val, threadName, currentThread);
                    if (driver != null) return driver;
                }
                Object driver = inspectDeclaredFields(cls, null, threadName, currentThread, null, 0);
                if (driver != null) return driver;
                cls = cls.getSuperclass();
            }
            return null;
        }

        private Object inspectDeclaredFields(Class<?> cls, Object instance, String threadName, Thread currentThread,
                                             Set<Object> visited, int depth) {
            Field[] fields;
            try {
                fields = cls.getDeclaredFields();
            } catch (Throwable t) {
                return null;
            }

            for (Field f : fields) {
                boolean isStatic = Modifier.isStatic(f.getModifiers());
                if (instance == null && !isStatic) continue;
                Class<?> type = f.getType();
                if (type.isPrimitive() || type == String.class || Number.class.isAssignableFrom(type)
                        || type == Boolean.class || type.getName().contains("Logger")) {
                    continue;
                }
                if (!trySetAccessible(f)) {
                    continue;
                }
                try {
                    Object val = f.get(isStatic ? null : instance);
                    Object driver = extractDriverFromCandidate(val, threadName, currentThread);
                    if (driver != null) return driver;

                    if (visited != null && depth < 2 && val != null && !isJdkInternalClass(val.getClass())) {
                        String fn = f.getName().toLowerCase();
                        String tn = val.getClass().getName().toLowerCase();
                        if (fn.contains("driver") || fn.contains("browser") || fn.contains("config")
                                || tn.contains("webdriver") || tn.contains("driverconfig")) {
                            driver = inspectObjectForWebDriver(val, threadName, currentThread, visited, depth + 1);
                            if (driver != null) return driver;
                        }
                    }
                } catch (Throwable ignored) {}
            }
            return null;
        }

        private Object invokeSafeZeroArgMethod(Class<?> startClass, Object instance, String methodName) {
            try {
                Method m = startClass.getMethod(methodName);
                if (instance == null && !Modifier.isStatic(m.getModifiers())) return null;
                if (trySetAccessible(m)) {
                    return m.invoke(Modifier.isStatic(m.getModifiers()) ? null : instance);
                }
            } catch (Throwable ignored) {}

            Class<?> cls = startClass;
            while (cls != null && !isJdkInternalClass(cls)) {
                try {
                    Method m = cls.getDeclaredMethod(methodName);
                    if (instance == null && !Modifier.isStatic(m.getModifiers())) return null;
                    if (trySetAccessible(m)) {
                        return m.invoke(Modifier.isStatic(m.getModifiers()) ? null : instance);
                    }
                } catch (Throwable ignored) {}
                cls = cls.getSuperclass();
            }
            return null;
        }

        private Object extractDriverFromCandidate(Object candidate, String threadName, Thread currentThread) {
            if (candidate == null) return null;
            if (isSeleniumWebDriver(candidate)) return candidate;

            if (candidate instanceof ThreadLocal<?>) {
                Object tlVal = ((ThreadLocal<?>) candidate).get();
                if (isSeleniumWebDriver(tlVal)) return tlVal;
            }

            if (candidate instanceof Map<?, ?>) {
                Map<?, ?> map = (Map<?, ?>) candidate;
                Object byName = map.get(threadName);
                if (isSeleniumWebDriver(byName)) return byName;

                Object byThread = map.get(currentThread);
                if (isSeleniumWebDriver(byThread)) return byThread;

                Object byId = map.get(currentThread.getId());
                if (isSeleniumWebDriver(byId)) return byId;

                Object byWds = map.get("WDS.browser");
                if (isSeleniumWebDriver(byWds)) return byWds;
            }
            return null;
        }

        private boolean trySetAccessible(java.lang.reflect.AccessibleObject member) {
            if (member instanceof java.lang.reflect.Member) {
                java.lang.reflect.Member m = (java.lang.reflect.Member) member;
                if (Modifier.isPublic(m.getModifiers()) && Modifier.isPublic(m.getDeclaringClass().getModifiers())) {
                    return true;
                }
            }
            try {
                member.setAccessible(true);
                return true;
            } catch (RuntimeException ignored) {
                // Handles Java 17+ InaccessibleObjectException and SecurityException without Java 9+ imports
                return false;
            }
        }

        private boolean isJdkInternalClass(Class<?> cls) {
            if (cls == null || cls == Object.class) return true;
            String name = cls.getName();
            return name.startsWith("java.")
                    || name.startsWith("javax.")
                    || name.startsWith("sun.")
                    || name.startsWith("com.sun.")
                    || name.startsWith("jdk.");
        }

        private boolean isSeleniumWebDriver(Object obj) {
            if (obj == null) return false;
            Class<?> cls = obj.getClass();
            while (cls != null) {
                if ("org.openqa.selenium.remote.RemoteWebDriver".equals(cls.getName())
                        || implementsInterface(cls, "org.openqa.selenium.WebDriver")) {
                    return true;
                }
                cls = cls.getSuperclass();
            }
            return false;
        }

        private boolean implementsInterface(Class<?> cls, String targetInterface) {
            for (Class<?> iface : cls.getInterfaces()) {
                if (targetInterface.equals(iface.getName()) || implementsInterface(iface, targetInterface)) {
                    return true;
                }
            }
            return false;
        }
    }
    
    
    private static class RowRecord {
        String transaction;
        long domLoaded;
        long loadTime;
        String isApi;
        String resourceType;
        String method;
        String url;
        String status;
        long duration;
        boolean success;
        String iteration;
        String jsHeap;
        String resources;
        String currentUrl;

        Object getColumnValue(int col) {
            switch (col) {
                case 0: return transaction;
                case 1: return domLoaded;
                case 2: return loadTime;
                case 3: return isApi;
                case 4: return resourceType;
                case 5: return method;
                case 6: return url;
                case 7: return status;
                case 8: return duration;
                case 9: return success ? "PASS" : "FAIL";
                case 10: return iteration;
                case 11: return jsHeap;
                case 12: return resources;
                case 13: return currentUrl;
                default: return "";
            }
        }
    }

    /**
     * ArrayDeque-backed TableModel that supports O(1) FIFO eviction/append and
     * fires a single TableModelEvent per batched flush instead of per-row repaints.
     */
    private static class FifoTableModel extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        private final Deque<RowRecord> rows = new ArrayDeque<>();
        private RowRecord[] snapshot = new RowRecord[0];
        private boolean dirty = false;

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return COLUMNS.length;
        }

        @Override
        public String getColumnName(int column) {
            return COLUMNS[column];
        }

        @Override
        public boolean isCellEditable(int rowIndex, int columnIndex) {
            return false;
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            if (dirty) {
                snapshot = rows.toArray(new RowRecord[0]);
                dirty = false;
            }
            if (rowIndex < 0 || rowIndex >= snapshot.length) {
                return "";
            }
            return snapshot[rowIndex].getColumnValue(columnIndex);
        }

        void appendRow(RowRecord rec) {
            rows.addLast(rec);
            dirty = true;
        }

        RowRecord evictOldest() {
            RowRecord removed = rows.pollFirst();
            if (removed != null) {
                dirty = true;
            }
            return removed;
        }

        void clearRows() {
            rows.clear();
            snapshot = new RowRecord[0];
            dirty = false;
            fireTableDataChanged();
        }

        void commitBatch() {
            if (dirty) {
                snapshot = rows.toArray(new RowRecord[0]);
                dirty = false;
                fireTableDataChanged();
            }
        }
    }

    public ApiCaptureListenerGui() {
        super();
        log.info("ApiCaptureListenerGui Loaded");
        initGui();
    }

    @Override
    public TestElement createTestElement() {
        ResultCollector collector = new AutoCaptureResultCollector();
        configureTestElement(collector);
        return collector;
    }

    @Override
    public String getStaticLabel() {
        return "API Capture Listener";
    }

    @Override
    public String getLabelResource() {
        return null;
    }

    private void initGui() {
        setLayout(new BorderLayout(0, 5));
        setBorder(makeBorder());

        flushTimer = new javax.swing.Timer(FLUSH_INTERVAL_MS, e -> flushPendingRecords());
        flushTimer.setRepeats(false);

        JPanel northContainer = new JPanel();
        northContainer.setLayout(new BoxLayout(northContainer, BoxLayout.Y_AXIS));
        northContainer.add(makeTitlePanel());
        northContainer.add(createFilterPanel());
        northContainer.add(createSummaryPanel());

        add(northContainer, BorderLayout.NORTH);

        JTable table = new JTable(tableModel);
        table.setAutoCreateRowSorter(true);
        table.setFillsViewportHeight(true);
        table.setRowHeight(22);
        add(new JScrollPane(table), BorderLayout.CENTER);

        add(createBottomPanel(), BorderLayout.SOUTH);
    }

    private JPanel createFilterPanel() {
        JPanel filterPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        filterPanel.setBorder(new TitledBorder("Capture & Filter Settings"));

        filterPanel.add(new JLabel("Max Settle Wait (ms):"));
        settleWaitField = new JTextField(6);
        settleWaitField.setToolTipText("Max wait for APIs to finish (defaults to 2000 ms if blank). Exits early once APIs settle.");
        filterPanel.add(settleWaitField);

        filterPanel.add(new JLabel("Transaction:"));
        txFilterField = new JTextField(10);
        filterPanel.add(txFilterField);

        filterPanel.add(new JLabel("API Filter (empty = ALL, or e.g. abcd.com, abcd.com/login):"));
        apiFilterField = new JTextField(22);
        filterPanel.add(apiFilterField);

        regexCheckBox = new JCheckBox("RegEx");
        filterPanel.add(regexCheckBox);

        fifoLimitCheckBox = new JCheckBox("Limit to latest 500 rows (FIFO)", true);
        fifoLimitCheckBox.setToolTipText("Keep only the newest 500 rows in the GUI table (CSV output still logs 100% of captured rows).");
        fifoLimitCheckBox.addActionListener(e -> refreshTable());
        filterPanel.add(fifoLimitCheckBox);

        JButton applyBtn = new JButton("Apply Settings");
        applyBtn.addActionListener(e -> {
            syncSystemProperties();
            refreshTable();
        });
        filterPanel.add(applyBtn);

        JButton resetBtn = new JButton("Reset");
        resetBtn.addActionListener(e -> {
            settleWaitField.setText("");
            txFilterField.setText("");
            apiFilterField.setText("");
            regexCheckBox.setSelected(false);
            fifoLimitCheckBox.setSelected(true);
            syncSystemProperties();
            refreshTable();
        });
        filterPanel.add(resetBtn);

        return filterPanel;
    }

    private JPanel createSummaryPanel() {
        JPanel summaryPanel = new JPanel(new BorderLayout());
        summaryPanel.setBorder(new TitledBorder("Test Summary Info"));
        summaryLabel = new JLabel("  Visible Samples: 0 (Total Captured: 0)  |  Avg Time: 0 ms  |  Max Time: 0 ms  |  Errors: 0");
        summaryLabel.setFont(summaryLabel.getFont().deriveFont(Font.BOLD, 12f));
        summaryPanel.add(summaryLabel, BorderLayout.CENTER);
        return summaryPanel;
    }

    private JPanel createBottomPanel() {
        JPanel bottomPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 15, 5));
        JButton saveBtn = new JButton("Save Table Data");
        saveBtn.addActionListener(e -> exportTableToCsv());
        bottomPanel.add(saveBtn);
        return bottomPanel;
    }

    private long getParsedSettleWaitMs() {
        if (settleWaitField == null) return 2000L;
        String raw = settleWaitField.getText().trim();
        if (raw.isEmpty()) return 2000L;
        try {
            return Math.max(0L, Long.parseLong(raw));
        } catch (NumberFormatException e) {
            return 2000L;
        }
    }

    private void syncSystemProperties() {
        System.setProperty("apicapture.gui.settleMs", String.valueOf(getParsedSettleWaitMs()));

        if (apiFilterField != null) {
            System.setProperty("apicapture.gui.filter", apiFilterField.getText().trim());
        }
        if (getFilePanel() instanceof FilePanel) {
            String filename = ((FilePanel) getFilePanel()).getFilename();
            System.setProperty("apicapture.gui.filepath", filename != null ? filename.trim() : "");
        }
    }

    @Override
    public void configure(TestElement el) {
        super.configure(el);
        if (apiFilterField != null) {
            settleWaitField.setText(el.getPropertyAsString(PROP_SETTLE_MS, ""));
            apiFilterField.setText(el.getPropertyAsString(PROP_API_FILTER, ""));
            txFilterField.setText(el.getPropertyAsString(PROP_TX_FILTER, ""));
            regexCheckBox.setSelected(el.getPropertyAsBoolean(PROP_USE_REGEX, false));
            fifoLimitCheckBox.setSelected(el.getPropertyAsBoolean(PROP_LIMIT_500, true));
            syncSystemProperties();
        }
    }

    @Override
    public void modifyTestElement(TestElement el) {
        super.modifyTestElement(el);
        if (apiFilterField != null) {
            el.setProperty(PROP_SETTLE_MS, settleWaitField.getText().trim());
            el.setProperty(PROP_API_FILTER, apiFilterField.getText().trim());
            el.setProperty(PROP_TX_FILTER, txFilterField.getText().trim());
            el.setProperty(PROP_USE_REGEX, regexCheckBox.isSelected());
            el.setProperty(PROP_LIMIT_500, fifoLimitCheckBox.isSelected());
            syncSystemProperties();
        }
    }

    @Override
    public void clearGui() {
        super.clearGui();
        if (settleWaitField != null) settleWaitField.setText("");
        if (apiFilterField != null) apiFilterField.setText("");
        if (txFilterField != null) txFilterField.setText("");
        if (regexCheckBox != null) regexCheckBox.setSelected(false);
        if (fifoLimitCheckBox != null) fifoLimitCheckBox.setSelected(true);
    }

    @Override
    public void add(final SampleResult sample) {
        if (sample == null) return;
        enqueueSampleRecords(sample);
        if (flushScheduled.compareAndSet(false, true)) {
            SwingUtilities.invokeLater(() -> {
                if (flushTimer != null) {
                    flushTimer.restart();
                } else {
                    flushPendingRecords();
                }
            });
        }
    }

    private void enqueueSampleRecords(SampleResult sample) {
        String pHeaders = sample.getResponseHeaders();
        String txFromHeader = extractHeaderString(pHeaders, "X-Transaction", "");
        String txName = !txFromHeader.isEmpty() ? txFromHeader : sample.getSampleLabel();
        long domLoaded = extractHeaderLong(pHeaders, "X-DOMLoaded");
        long loadTime = extractHeaderLong(pHeaders, "X-LoadTime");
        String iteration = extractHeaderString(pHeaders, "X-Iteration", "1");
        String jsHeap = extractHeaderString(pHeaders, "X-JSHeap", "0.00");
        String resources = extractHeaderString(pHeaders, "X-TotalResources", "0");
        String currentUrl = extractHeaderString(pHeaders, "X-CurrentURL", "");

        SampleResult[] subResults = sample.getSubResults();
        boolean hasCapturedSubResults = false;
        if (subResults != null) {
            for (SampleResult sub : subResults) {
                if (!extractHeaderString(sub.getResponseHeaders(), "X-Method", "").isEmpty()) {
                    hasCapturedSubResults = true;
                    break;
                }
            }
        }
        boolean isFallbackParent = !hasCapturedSubResults
                && "TX".equals(extractHeaderString(pHeaders, "X-IsAPI", ""));

        if (!isFallbackParent && subResults != null && subResults.length > 0) {
            for (SampleResult sub : subResults) {
                String sHeaders = sub.getResponseHeaders();
                if (hasCapturedSubResults && extractHeaderString(sHeaders, "X-Method", "").isEmpty()) {
                    continue;
                }
                RowRecord rec = new RowRecord();
                rec.transaction = txName;
                rec.domLoaded = domLoaded > 0 ? domLoaded : extractHeaderLong(sHeaders, "X-DOMLoaded");
                rec.loadTime = loadTime > 0 ? loadTime : extractHeaderLong(sHeaders, "X-LoadTime");
                rec.isApi = extractHeaderString(sHeaders, "X-IsAPI", "ASSET");
                rec.resourceType = extractHeaderString(sHeaders, "X-ResourceType", "other");
                rec.iteration = extractHeaderString(sHeaders, "X-Iteration", iteration);
                rec.jsHeap = extractHeaderString(sHeaders, "X-JSHeap", jsHeap);
                rec.resources = extractHeaderString(sHeaders, "X-TotalResources", resources);
                rec.currentUrl = extractHeaderString(sHeaders, "X-CurrentURL", currentUrl);

                String label = sub.getSampleLabel();
                String method = sub.getResponseMessage();
                String url = sub.getUrlAsString();

                if (url == null || url.isEmpty()) {
                    int spaceIdx = label.indexOf(' ');
                    if (spaceIdx > 0) {
                        method = label.substring(0, spaceIdx);
                        url = label.substring(spaceIdx + 1);
                    } else {
                        method = "GET";
                        url = label;
                    }
                }

                rec.method = (method != null && !method.isEmpty()) ? method : "GET";
                rec.url = url;
                rec.status = sub.getResponseCode();
                rec.duration = sub.getTime();
                rec.success = sub.isSuccessful();

                pendingQueue.offer(rec);
            }
        } else {
            RowRecord rec = new RowRecord();
            rec.transaction = txName;
            rec.domLoaded = domLoaded;
            rec.loadTime = loadTime;
            rec.isApi = extractHeaderString(pHeaders, "X-IsAPI", "TX");
            rec.resourceType = extractHeaderString(pHeaders, "X-ResourceType", "document");
            rec.iteration = iteration;
            rec.jsHeap = jsHeap;
            rec.resources = resources;
            rec.currentUrl = currentUrl;
            rec.method = sample.getResponseMessage() != null && !sample.getResponseMessage().isEmpty()
                    ? sample.getResponseMessage() : "TX";
            rec.url = sample.getUrlAsString() != null && !sample.getUrlAsString().isEmpty()
                    ? sample.getUrlAsString()
                    : (!currentUrl.isEmpty() ? currentUrl : txName);
            rec.status = sample.getResponseCode();
            rec.duration = sample.getTime();
            rec.success = sample.isSuccessful();

            pendingQueue.offer(rec);
        }
    }

    private void flushPendingRecords() {
        flushScheduled.set(false);
        if (pendingQueue.isEmpty()) {
            return;
        }

        boolean fifoEnabled = isFifoLimitEnabled();
        syncFilterCache();

        RowRecord rec;
        while ((rec = pendingQueue.poll()) != null) {
            totalCapturedCount++;
            allRecords.addLast(rec);
            if (fifoEnabled && allRecords.size() > MAX_FIFO_ROWS) {
                allRecords.pollFirst();
            }

            if (matchesFilter(rec)) {
                addVisibleRecord(rec);
                if (fifoEnabled && tableModel.getRowCount() > MAX_FIFO_ROWS) {
                    evictOldestVisibleRecord();
                }
            }
        }

        tableModel.commitBatch();
        updateSummary();

        if (!pendingQueue.isEmpty() && flushScheduled.compareAndSet(false, true) && flushTimer != null) {
            flushTimer.restart();
        }
    }

    private boolean isFifoLimitEnabled() {
        return fifoLimitCheckBox == null || fifoLimitCheckBox.isSelected();
    }

    private void addVisibleRecord(RowRecord rec) {
        tableModel.appendRow(rec);
        visibleCount++;
        visibleTotalDuration += rec.duration;
        if (!rec.success) {
            visibleErrors++;
        }
        while (!maxDurationDeque.isEmpty() && maxDurationDeque.peekLast() < rec.duration) {
            maxDurationDeque.removeLast();
        }
        maxDurationDeque.addLast(rec.duration);
    }

    private void evictOldestVisibleRecord() {
        RowRecord evicted = tableModel.evictOldest();
        if (evicted != null) {
            visibleCount--;
            visibleTotalDuration -= evicted.duration;
            if (!evicted.success) {
                visibleErrors--;
            }
            if (!maxDurationDeque.isEmpty() && maxDurationDeque.peekFirst() == evicted.duration) {
                maxDurationDeque.removeFirst();
            }
        }
    }

    private void resetVisibleCounters() {
        visibleCount = 0;
        visibleTotalDuration = 0L;
        visibleErrors = 0;
        maxDurationDeque.clear();
    }

    private long extractHeaderLong(String headers, String key) {
        String val = extractHeaderString(headers, key, "0");
        try {
            return Long.parseLong(val);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private String extractHeaderString(String headers, String key, String defaultVal) {
        if (headers == null || headers.isEmpty()) return defaultVal;
        for (String line : headers.split("\\r?\\n")) {
            if (line.startsWith(key + ":")) {
                return line.substring(key.length() + 1).trim();
            }
        }
        return defaultVal;
    }

    private void syncFilterCache() {
        String txFilter = txFilterField != null ? txFilterField.getText().trim() : "";
        String apiFilter = apiFilterField != null ? apiFilterField.getText().trim() : "";
        boolean useRegex = regexCheckBox != null && regexCheckBox.isSelected();

        if (txFilter.equals(cachedTxFilter) && apiFilter.equals(cachedApiFilter) && useRegex == cachedUseRegex) {
            return;
        }

        cachedTxFilter = txFilter;
        cachedApiFilter = apiFilter;
        cachedUseRegex = useRegex;
        cachedTxPattern = null;
        cachedApiPattern = null;
        cachedApiTokens = new String[0];

        if (useRegex) {
            if (!txFilter.isEmpty()) {
                try {
                    cachedTxPattern = Pattern.compile(txFilter, Pattern.CASE_INSENSITIVE);
                } catch (Exception ignored) {}
            }
            if (!apiFilter.isEmpty()) {
                try {
                    cachedApiPattern = Pattern.compile(apiFilter, Pattern.CASE_INSENSITIVE);
                } catch (Exception ignored) {}
            }
        } else if (!apiFilter.isEmpty()) {
            String[] rawTokens = apiFilter.split("[,;\\n]+");
            List<String> normalized = new ArrayList<>(rawTokens.length);
            for (String token : rawTokens) {
                String t = token.trim().toLowerCase();
                if (!t.isEmpty()) {
                    normalized.add(t);
                }
            }
            cachedApiTokens = normalized.toArray(new String[0]);
        }
    }

    private boolean matchesFilter(RowRecord rec) {
        syncFilterCache();

        if (!cachedTxFilter.isEmpty()) {
            String tx = rec.transaction != null ? rec.transaction : "";
            if (cachedUseRegex) {
                if (cachedTxPattern != null && !cachedTxPattern.matcher(tx).find()) {
                    return false;
                }
            } else if (!tx.toLowerCase().contains(cachedTxFilter.toLowerCase())) {
                return false;
            }
        }

        if (cachedApiFilter.isEmpty()) {
            return true;
        }

        String url = rec.url != null ? rec.url : "";
        if (cachedUseRegex) {
            return cachedApiPattern == null || cachedApiPattern.matcher(url).find();
        } else {
            String urlLower = url.toLowerCase();
            for (String t : cachedApiTokens) {
                if (urlLower.contains(t)) {
                    return true;
                }
            }
            return false;
        }
    }

    private void refreshTable() {
        flushPendingRecords();
        boolean fifoEnabled = isFifoLimitEnabled();
        if (fifoEnabled) {
            while (allRecords.size() > MAX_FIFO_ROWS) {
                allRecords.pollFirst();
            }
        }

        syncFilterCache();
        tableModel.clearRows();
        resetVisibleCounters();

        for (RowRecord rec : allRecords) {
            if (matchesFilter(rec)) {
                addVisibleRecord(rec);
                if (fifoEnabled && tableModel.getRowCount() > MAX_FIFO_ROWS) {
                    evictOldestVisibleRecord();
                }
            }
        }
        tableModel.commitBatch();
        updateSummary();
    }

    private void updateSummary() {
        long avg = visibleCount > 0 ? (visibleTotalDuration / visibleCount) : 0L;
        long maxDur = maxDurationDeque.isEmpty() ? 0L : maxDurationDeque.peekFirst();
        summaryLabel.setText(String.format(
                "  Visible Samples: %d (Total Captured: %d)  |  Avg Time: %d ms  |  Max Time: %d ms  |  Errors: %d",
                visibleCount, totalCapturedCount, avg, maxDur, visibleErrors));
    }

    private void exportTableToCsv() {
        flushPendingRecords();
        JFileChooser chooser = new JFileChooser();
        chooser.setSelectedFile(new File("filtered-api-metrics.csv"));
        if (chooser.showSaveDialog(this) == JFileChooser.APPROVE_OPTION) {
            File file = chooser.getSelectedFile();
            try (PrintWriter out = new PrintWriter(new FileWriter(file))) {
                out.println(String.join(",", COLUMNS));
                for (int i = 0; i < tableModel.getRowCount(); i++) {
                    StringBuilder row = new StringBuilder();
                    for (int j = 0; j < tableModel.getColumnCount(); j++) {
                        if (j > 0) row.append(",");
                        Object val = tableModel.getValueAt(i, j);
                        if (val instanceof Number) {
                            row.append(val);
                        } else {
                            row.append(CsvWriter.escapeCsv(val != null ? String.valueOf(val) : ""));
                        }
                    }
                    out.println(row);
                }
                JOptionPane.showMessageDialog(this, "Saved to " + file.getAbsolutePath());
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(this, "Error saving file: " + ex.getMessage(), "Error", JOptionPane.ERROR_MESSAGE);
            }
        }
    }

    @Override
    public void clearData() {
        pendingQueue.clear();
        flushScheduled.set(false);

        Runnable clearTask = () -> {
            if (flushTimer != null) {
                flushTimer.stop();
            }
            allRecords.clear();
            totalCapturedCount = 0L;
            resetVisibleCounters();
            tableModel.clearRows();
            updateSummary();
        };
        if (SwingUtilities.isEventDispatchThread()) {
            clearTask.run();
        } else {
            SwingUtilities.invokeLater(clearTask);
        }
    }
}