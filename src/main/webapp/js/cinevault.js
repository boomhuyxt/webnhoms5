(function () {
    "use strict";

    const API_BASE = "resources";
    const CRC32_TABLE = buildCrc32Table();

    const state = {
        activeTab: "module3",
        logTimer: null,
        storedResults: {},
        selectedEventKey: "latest",
        latestEventKey: null
    };

    function $(id) {
        return document.getElementById(id);
    }

    function el(tag, className, text) {
        const node = document.createElement(tag);
        if (className) {
            node.className = className;
        }
        if (text !== undefined && text !== null) {
            node.textContent = String(text);
        }
        return node;
    }

    function clearNode(node) {
        while (node.firstChild) {
            node.removeChild(node.firstChild);
        }
    }

    function buildCrc32Table() {
        const table = new Uint32Array(256);
        for (let i = 0; i < 256; i++) {
            let c = i;
            for (let j = 0; j < 8; j++) {
                c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
            }
            table[i] = c >>> 0;
        }
        return table;
    }

    function computeCrc32Hex(uint8Array) {
        let crc = 0xffffffff;
        for (let i = 0; i < uint8Array.length; i++) {
            crc = CRC32_TABLE[(crc ^ uint8Array[i]) & 0xff] ^ (crc >>> 8);
        }
        return ((crc ^ 0xffffffff) >>> 0).toString(16).padStart(8, "0");
    }

    function formatBytes(bytes) {
        if (!Number.isFinite(bytes) || bytes < 0) return "0 B";
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + " KB";
        return (bytes / (1024 * 1024)).toFixed(2) + " MB";
    }

    async function fetchJson(url, options) {
        const response = await fetch(url, options);
        const raw = await response.text();
        let data = {};
        try {
            data = raw ? JSON.parse(raw) : {};
        } catch (err) {
            throw new Error("Phản hồi không phải JSON (HTTP " + response.status + ")");
        }
        if (!response.ok) {
            throw new Error(data.error || ("Yêu cầu thất bại (HTTP " + response.status + ")"));
        }
        return data;
    }

    function setInlineStatus(id, message, isError) {
        const node = $(id);
        node.textContent = message || "";
        node.classList.toggle("is-error", Boolean(isError));
    }

    /* ==================== TABS ==================== */
    function initTabs() {
        const buttons = document.querySelectorAll(".tab-btn");
        buttons.forEach(btn => {
            btn.addEventListener("click", () => switchTab(btn.dataset.tab));
        });
    }

    function switchTab(tabId) {
        state.activeTab = tabId;
        document.querySelectorAll(".tab-btn").forEach(btn => {
            const active = btn.dataset.tab === tabId;
            btn.classList.toggle("active", active);
            btn.setAttribute("aria-selected", String(active));
        });
        document.querySelectorAll(".tab-panel").forEach(panel => {
            panel.classList.toggle("active", panel.id === "panel-" + tabId);
        });
        if (tabId === "module4") {
            refreshTcpStatus();
            refreshLogs();
            startLogPolling();
        } else {
            stopLogPolling();
        }
    }

    /* ==================== MODULE 3 ==================== */
    function readSlotParams() {
        return {
            initialSlots: Number($("slotInitial").value),
            requesterCount: Number($("slotRequesters").value),
            delayMillis: Number($("slotDelay").value),
            poolSize: Number($("slotPoolSize").value)
        };
    }

    function setSlotButtonsDisabled(disabled) {
        $("btnRunUnsync").disabled = disabled;
        $("btnRunSync").disabled = disabled;
        $("btnRunCompare").disabled = disabled;
    }

    async function runSingleSimulation(mode) {
        setSlotButtonsDisabled(true);
        setInlineStatus("slotRunStatus", "Đang chạy mô phỏng " + mode + "...", false);
        try {
            const params = readSlotParams();
            params.mode = mode;
            const result = await fetchJson(API_BASE + "/slots/simulate", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(params)
            });

            if (mode === "UNSYNCHRONIZED") {
                renderResultCard("cardUnsync", result, "Không synchronized", "Chế độ 1 — Race Condition");
                state.storedResults.UNSYNCHRONIZED = result;
            } else {
                renderResultCard("cardSync", result, "Có synchronized", "Chế độ 2 — Đồng bộ hóa an toàn");
                state.storedResults.SYNCHRONIZED = result;
            }
            state.latestEventKey = mode;
            state.selectedEventKey = mode;
            renderEventSourceButtons();
            renderEventsTable(result);
            setInlineStatus("slotRunStatus",
                "Hoàn tất trong " + result.durationMs + " ms — còn lại: " + result.finalRemainingSlots, false);
        } catch (err) {
            setInlineStatus("slotRunStatus", err.message, true);
        } finally {
            setSlotButtonsDisabled(false);
        }
    }

    async function runComparison() {
        setSlotButtonsDisabled(true);
        setInlineStatus("slotRunStatus", "Đang chạy cả 4 kịch bản Thread & CompletableFuture...", false);
        try {
            const params = readSlotParams();
            const report = await fetchJson(API_BASE + "/slots/compare", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(params)
            });

            renderResultCard("cardUnsync", report.threadUnsynchronized, "Không synchronized", "Chế độ 1 — Race Condition");
            renderResultCard("cardSync", report.threadSynchronized, "Có synchronized", "Chế độ 2 — Đồng bộ hóa an toàn");
            renderCompareTable(report);

            state.storedResults = {
                UNSYNCHRONIZED: report.threadUnsynchronized,
                SYNCHRONIZED: report.threadSynchronized,
                COMPLETABLE_FUTURE_UNSYNCHRONIZED: report.completableFutureUnsynchronized,
                COMPLETABLE_FUTURE_SYNCHRONIZED: report.completableFutureSynchronized
            };
            state.latestEventKey = "UNSYNCHRONIZED";
            state.selectedEventKey = "UNSYNCHRONIZED";
            renderEventSourceButtons();
            renderEventsTable(report.threadUnsynchronized);
            setInlineStatus("slotRunStatus", "Đã hoàn tất đối chiếu 4 chế độ.", false);
        } catch (err) {
            setInlineStatus("slotRunStatus", err.message, true);
        } finally {
            setSlotButtonsDisabled(false);
        }
    }

    function renderResultCard(cardId, result, badgeText, titleText) {
        const card = $(cardId);
        card.classList.remove("empty", "is-race", "is-safe");
        card.classList.add(result.raceConditionDetected ? "is-race" : "is-safe");
        clearNode(card);

        const head = el("div", "result-head");
        const left = el("div");
        left.appendChild(el("span",
            "badge " + (result.raceConditionDetected ? "badge-danger" : "badge-success"),
            badgeText));
        left.appendChild(el("h3", null, titleText));

        const remaining = el("span",
            "big-remaining " + (result.raceConditionDetected ? "is-bad" : "is-ok"),
            String(result.finalRemainingSlots));
        remaining.title = "Số suất tải còn lại cuối cùng (availableSlots)";

        head.appendChild(left);
        head.appendChild(remaining);
        card.appendChild(head);

        const kpis = el("div", "kpi-strip");
        const items = [
            ["Đã cấp / Mở", result.grantedCount + " / " + result.initialSlots],
            ["Từ chối", result.rejectedCount],
            ["Cấp vượt (Oversold)", result.oversoldCount],
            ["Lost Updates", result.lostUpdates],
            ["Thời gian", result.durationMs + " ms"],
            ["Số luồng thực thi", result.distinctWorkerThreads]
        ];
        items.forEach(([label, val]) => {
            const box = el("div", "kpi-box");
            box.appendChild(el("span", null, label));
            box.appendChild(el("strong", null, String(val)));
            kpis.appendChild(box);
        });
        card.appendChild(kpis);

        const maxChips = 32;
        const totalToDraw = Math.min(result.grantedCount, maxChips);
        card.appendChild(el("div", "slot-visual-label",
            "Biểu diễn trực quan suất đã cấp (xanh: hợp lệ ≤ " + result.initialSlots + ", đỏ: cấp vượt):"));
        const chips = el("div", "slot-blocks");
        for (let i = 1; i <= totalToDraw; i++) {
            const oversold = i > result.initialSlots;
            chips.appendChild(el("span", oversold ? "slot-chip oversold" : "slot-chip", String(i)));
        }
        if (result.grantedCount > maxChips) {
            chips.appendChild(el("span", "slot-chip oversold", "+" + (result.grantedCount - maxChips)));
        }
        if (totalToDraw === 0) {
            chips.appendChild(el("span", "muted small", "Không có suất nào được cấp."));
        }
        card.appendChild(chips);

        const conclusion = result.raceConditionDetected
            ? "Phát hiện Race Condition! Kỳ vọng còn lại " + result.expectedRemainingSlots
              + " nhưng thực tế còn " + result.finalRemainingSlots
              + " (cấp vượt " + result.oversoldCount + ", lost update " + result.lostUpdates + ")."
            : "Toàn vẹn tuyệt đối: còn lại đúng " + result.finalRemainingSlots
              + ", không cấp vượt và không xảy ra lost update.";
        card.appendChild(el("p", "small " + (result.raceConditionDetected ? "text-bad" : "text-ok"), conclusion));
    }

    function renderCompareTable(report) {
        $("slotSummaryCard").classList.remove("hidden");
        $("slotSummaryNote").textContent = report.summaryNote;
        const body = $("slotCompareBody");
        clearNode(body);

        const rows = [
            report.threadUnsynchronized,
            report.threadSynchronized,
            report.completableFutureUnsynchronized,
            report.completableFutureSynchronized
        ];

        rows.forEach(r => {
            const tr = el("tr");
            tr.appendChild(el("td", null, r.modeLabel));
            tr.appendChild(el("td", "num " + (r.finalRemainingSlots < 0 ? "text-bad" : "text-ok"), r.finalRemainingSlots));
            tr.appendChild(el("td", "num", r.expectedRemainingSlots));
            tr.appendChild(el("td", "num", r.grantedCount));
            tr.appendChild(el("td", "num", r.rejectedCount));
            tr.appendChild(el("td", "num " + (r.oversoldCount > 0 ? "text-bad" : ""), r.oversoldCount));
            tr.appendChild(el("td", "num " + (r.lostUpdates > 0 ? "text-bad" : ""), r.lostUpdates));
            tr.appendChild(el("td", "num", r.distinctWorkerThreads));
            tr.appendChild(el("td", "num", r.durationMs + " ms"));
            const statusTd = el("td");
            statusTd.appendChild(el("span",
                "badge " + (r.raceConditionDetected ? "badge-danger" : "badge-success"),
                r.raceConditionDetected ? "RACE CONDITION" : "AN TOÀN"));
            tr.appendChild(statusTd);
            body.appendChild(tr);
        });
    }

    function renderEventSourceButtons() {
        const wrap = $("slotEventFilterWrap");
        clearNode(wrap);
        const labels = {
            UNSYNCHRONIZED: "Thread Unsync",
            SYNCHRONIZED: "Thread Sync",
            COMPLETABLE_FUTURE_UNSYNCHRONIZED: "CF Unsync",
            COMPLETABLE_FUTURE_SYNCHRONIZED: "CF Sync"
        };
        Object.keys(labels).forEach(key => {
            const data = state.storedResults[key];
            if (!data) return;
            const btn = el("button", "seg-btn" + (state.selectedEventKey === key ? " active" : ""), labels[key]);
            btn.type = "button";
            btn.addEventListener("click", () => {
                state.selectedEventKey = key;
                renderEventSourceButtons();
                renderEventsTable(data);
            });
            wrap.appendChild(btn);
        });
    }

    function renderEventsTable(result) {
        $("slotEventsCard").classList.remove("hidden");
        $("slotEventsMeta").textContent = result.modeLabel
            + " — " + result.events.length + " yêu cầu | Thông lượng: " + result.throughputReqPerSec + " req/s";
        const body = $("slotEventsBody");
        clearNode(body);

        result.events.forEach(ev => {
            const tr = el("tr");
            tr.appendChild(el("td", null, ev.workerId));
            tr.appendChild(el("td", "mono", ev.workerName));
            tr.appendChild(el("td", "mono muted", ev.threadName));
            tr.appendChild(el("td", "num", ev.observedBefore));
            tr.appendChild(el("td", "num " + (ev.valueAfter < 0 ? "text-bad" : ""), ev.valueAfter));
            tr.appendChild(el("td", "num", ev.elapsedMs));
            const resTd = el("td");
            resTd.appendChild(el("span",
                "badge " + (ev.granted ? (ev.valueAfter < 0 ? "badge-danger" : "badge-success") : "badge-info"),
                ev.granted ? "CẤP" : "TỪ CHỐI"));
            tr.appendChild(resTd);
            tr.appendChild(el("td", ev.valueAfter < 0 ? "text-bad" : "muted", ev.note));
            body.appendChild(tr);
        });
    }

    /* ==================== MODULE 4 ==================== */
    async function refreshTcpStatus() {
        try {
            const data = await fetchJson(API_BASE + "/tcp-log/status");
            const dot = $("tcpHeaderDot");
            dot.className = "dot " + (data.running ? "dot-ok"
                : (data.startupStatus === "PORT_IN_USE_EXTERNAL" ? "dot-warn" : "dot-bad"));

            const stateText = data.running
                ? "Đang chạy (Embedded)"
                : (data.startupStatus === "PORT_IN_USE_EXTERNAL"
                    ? "Cổng ngoài đang chạy"
                    : data.startupStatus);

            $("tcpHeaderLabel").textContent = "TCP :" + data.port + " — " + (data.running ? "Online" : stateText);
            $("logCountPill").textContent = data.logFileName + ": " + data.totalLines + " dòng";

            $("metaRunning").textContent = stateText;
            $("metaEndpoint").textContent = data.clientHost + ":" + data.port;
            $("metaReceived").textContent = String(data.totalMessagesReceived);
            $("metaVerified").textContent = String(data.totalVerifiedOk);
            $("metaMismatch").textContent = String(data.totalChecksumMismatch);

            updateSharedFilesDropdown(data.sharedFiles || []);
        } catch (err) {
            $("tcpHeaderDot").className = "dot dot-bad";
            $("tcpHeaderLabel").textContent = "TCP — lỗi kết nối API";
        }
    }

    function updateSharedFilesDropdown(files) {
        const select = $("sharedFileSelect");
        const previous = select.value;
        clearNode(select);
        select.appendChild(el("option", null, "— Nhập thủ công hoặc chọn tệp từ máy —")).value = "";

        files.forEach(file => {
            const opt = el("option", null, file.name + " (" + formatBytes(file.sizeBytes) + ")");
            opt.value = file.name;
            opt.dataset.size = String(file.sizeBytes);
            select.appendChild(opt);
        });

        if (previous && Array.from(select.options).some(o => o.value === previous)) {
            select.value = previous;
        }
    }

    function onSharedFileChange() {
        const select = $("sharedFileSelect");
        const selectedOption = select.options[select.selectedIndex];
        const useShared = Boolean(select.value);
        if (useShared) {
            $("tcpFileName").value = select.value;
            $("tcpSizeBytes").value = selectedOption.dataset.size || "0";
            $("tcpVaultMd5").value = "";
            $("tcpVaultCrc32").value = "";
            $("tcpVaultMd5").placeholder = "Server sẽ tự tính MD5 trực tiếp từ shared_data";
            $("tcpVaultCrc32").placeholder = "Server sẽ tự tính CRC32 trực tiếp từ shared_data";
        } else {
            $("tcpVaultMd5").placeholder = "Tự tính nếu chọn tệp trong shared_data";
            $("tcpVaultCrc32").placeholder = "VD: a1b2c3d4";
        }
    }

    async function onLocalFilePicked(event) {
        const file = event.target.files && event.target.files[0];
        if (!file) return;
        $("sharedFileSelect").value = "";
        $("tcpFileName").value = file.name;
        $("tcpSizeBytes").value = String(file.size);
        $("tcpVaultMd5").value = "";
        if (file.size <= 50 * 1024 * 1024) {
            setInlineStatus("tcpSendStatus", "Đang tính CRC32 cục bộ cho " + file.name + "...", false);
            try {
                const buf = await file.arrayBuffer();
                const crc = computeCrc32Hex(new Uint8Array(buf));
                $("tcpVaultCrc32").value = crc;
                setInlineStatus("tcpSendStatus", "Đã đọc tệp cục bộ: " + formatBytes(file.size) + " | CRC32: " + crc, false);
            } catch (err) {
                setInlineStatus("tcpSendStatus", "Không thể đọc tệp cục bộ: " + err.message, true);
            }
        } else {
            setInlineStatus("tcpSendStatus", "Tệp lớn (>50MB), vui lòng chép vào shared_data để server tự băm.", false);
        }
    }

    async function handleTcpSend(event) {
        event.preventDefault();
        const btn = $("btnTcpSend");
        btn.disabled = true;
        setInlineStatus("tcpSendStatus", "Đang gửi gói tin TCP...", false);

        const sharedName = $("sharedFileSelect").value;
        const payload = {
            fileName: sharedName || $("tcpFileName").value.trim(),
            key: $("tcpKey").value.trim(),
            sizeBytes: Number($("tcpSizeBytes").value),
            status: $("tcpStatus").value,
            useSharedFile: Boolean(sharedName),
            vaultMd5: $("tcpVaultMd5").value.trim() || "N/A",
            vaultCrc32: $("tcpVaultCrc32").value.trim() || "N/A",
            simulateCorruption: $("tcpCorruptCheck").checked
        };

        try {
            const result = await fetchJson(API_BASE + "/tcp-log/send", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(payload)
            });
            renderReceipt(result);
            if (result.acknowledged) {
                setInlineStatus("tcpSendStatus", "Server đã xác nhận ACK (" + result.roundTripMs + " ms).", false);
            } else {
                setInlineStatus("tcpSendStatus", result.errorMessage || "Server trả về NACK.", true);
            }
            refreshTcpStatus();
            refreshLogs();
        } catch (err) {
            setInlineStatus("tcpSendStatus", err.message, true);
        } finally {
            btn.disabled = false;
        }
    }

    function renderReceipt(result) {
        const box = $("tcpReceipt");
        box.classList.remove("hidden", "is-ack", "is-nack");
        box.classList.add(result.acknowledged ? "is-ack" : "is-nack");

        const badge = $("receiptBadge");
        badge.className = "badge " + (result.acknowledged ? "badge-success" : "badge-danger");
        badge.textContent = result.acknowledged
            ? "ACK — ĐÃ LƯU LOG TOÀN VẸN"
            : (result.corruptedSimulation ? "NACK — PHÁT HIỆN SAI CHECKSUM" : "LỖI / NACK");

        $("receiptRtt").textContent = "RTT: " + result.roundTripMs + " ms | " + result.host + ":" + result.port;
        $("receiptSent").textContent = result.sentPayload || "";
        $("receiptResponse").textContent = result.serverResponse || (result.errorMessage || "(Không có phản hồi)");
        $("receiptMsgMd5").textContent = result.msgMd5 || "—";
        $("receiptMsgCrc32").textContent = result.msgCrc32 || "—";
        $("receiptVaultMd5").textContent = result.vaultMd5 || "N/A";
        $("receiptVaultCrc32").textContent = result.vaultCrc32 || "N/A";
    }

    async function refreshLogs() {
        try {
            const data = await fetchJson(API_BASE + "/tcp-log/logs?limit=200");
            $("logFileMeta").textContent = data.logFilePath
                + " | " + data.totalLines + " dòng | " + formatBytes(data.fileSizeBytes);
            $("logCountPill").textContent = "server_log.txt: " + data.totalLines + " dòng";

            const term = $("logTerminal");
            const stickBottom = (term.scrollHeight - term.scrollTop - term.clientHeight) < 40;
            clearNode(term);

            if (!data.lines || data.lines.length === 0) {
                term.appendChild(el("div", "log-empty", "Chưa có dòng nhật ký nào trong server_log.txt."));
                return;
            }
            data.lines.forEach(line => {
                let cls = "other";
                if (line.includes("[VERIFIED_OK]")) cls = "ok";
                else if (line.includes("[CHECKSUM_MISMATCH]")) cls = "mismatch";
                else if (line.includes("[RAW_MESSAGE]")) cls = "raw";
                term.appendChild(el("div", "log-line " + cls, line));
            });
            if (stickBottom) {
                term.scrollTop = term.scrollHeight;
            }
        } catch (err) {
            $("logFileMeta").textContent = "Không đọc được server_log.txt: " + err.message;
        }
    }

    async function clearDemoLogs() {
        if (!window.confirm("Xóa toàn bộ nội dung server_log.txt để reset demo?")) {
            return;
        }
        try {
            await fetchJson(API_BASE + "/tcp-log/logs", { method: "DELETE" });
            refreshTcpStatus();
            refreshLogs();
        } catch (err) {
            setInlineStatus("tcpSendStatus", err.message, true);
        }
    }

    function startLogPolling() {
        stopLogPolling();
        if (!$("liveLogAuto").checked || state.activeTab !== "module4") {
            return;
        }
        state.logTimer = window.setInterval(() => {
            if (state.activeTab === "module4" && $("liveLogAuto").checked) {
                refreshLogs();
                refreshTcpStatus();
            }
        }, 2000);
    }

    function stopLogPolling() {
        if (state.logTimer !== null) {
            window.clearInterval(state.logTimer);
            state.logTimer = null;
        }
    }

    /* ==================== INIT ==================== */
    function init() {
        initTabs();

        $("btnRunUnsync").addEventListener("click", () => runSingleSimulation("UNSYNCHRONIZED"));
        $("btnRunSync").addEventListener("click", () => runSingleSimulation("SYNCHRONIZED"));
        $("btnRunCompare").addEventListener("click", runComparison);

        $("sharedFileSelect").addEventListener("change", onSharedFileChange);
        $("localVaultPicker").addEventListener("change", onLocalFilePicked);
        $("tcpSendForm").addEventListener("submit", handleTcpSend);
        $("btnRefreshStatus").addEventListener("click", () => {
            refreshTcpStatus();
            refreshLogs();
        });
        $("btnLogRefresh").addEventListener("click", refreshLogs);
        $("btnLogClear").addEventListener("click", clearDemoLogs);
        $("liveLogAuto").addEventListener("change", () => {
            if ($("liveLogAuto").checked) startLogPolling();
            else stopLogPolling();
        });

        refreshTcpStatus();
    }

    if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", init);
    } else {
        init();
    }
})();
