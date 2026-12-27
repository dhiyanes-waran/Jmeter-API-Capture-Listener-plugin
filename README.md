# Jmeter-API-Capture-Listener-plugin
Apache JMeter listener that automatically captures live browser network activity (XHR, Fetch APIs, and static resources) along with navigation telemetry for WebDriver Sampler scripts using the Chrome DevTools Protocol (CDP)—no manual initialization or script changes required.

helping pinpoint slow APIs, heavy resources, and rendering bottlenecks without modifying your test scripts.

Hooks directly into WebDriver Sampler execution to capture requests across any website with no Groovy boilerplate.

Logs Method, Status, Duration (ms), URL, Current URL, ResourceType, and IsAPI flags for XHR, Fetch, scripts, CSS, images, and links.

Captures DOM Loaded (ms), Load Time (ms), JS Heap (MB), and Total Resources, and exports them to JMeter variables (DCL_MS, LOAD_MS, JS_HEAP_MB, RESOURCE_COUNT, API_COUNT).

Includes a toggleable 500-row FIFO ring buffer with batched updates and O(1) summary stats to prevent listener freezing during long multi-iteration runs.

Supports live Transaction, API URL, and RegEx filtering in the GUI while streaming every captured row to a thread-safe CSV file.
