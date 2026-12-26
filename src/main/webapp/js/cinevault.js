(function () {
    "use strict";

    const API_BASE = "resources";
    const CRC32_TABLE = buildCrc32Table();

    const state = {
        activeTab: "module1",
        logTimer: null,
        storedResults: {},
        selectedEventKey: "latest",
        latestEventKey: null,
        sharedFiles: []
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
        while (node && node.firstChild) {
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
        if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(2) + " KB";
        return (bytes / (1024 * 1024)).toFixed(2) + " MB";
    }

    function formatNum(val, digits) {
        return Number.isFinite(val) ? val.toFixed(digits) : "N/A";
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

    async function tcpCommand(cmd) {
        const res = await fetch("m56-tcp?cmd=" + encodeURIComponent(cmd), {
            method: "POST",
            cache: "no-store"
        });
        return (await res.text()).trim();
    }

    function parseKv(line) {
        const out = {};
        (line || "").split("|").forEach(seg => {
            const idx = seg.indexOf("=");
            if (idx > 0) {
                out[seg.slice(0, idx)] = seg.slice(idx + 1);
            }
        });
        return out;
    }

    function setInlineStatus(id, message, isError) {
        const node = $(id);
        if (!node) return;
        node.textContent = message || "";
        node.classList.toggle("is-error", Boolean(isError));
    }

    function renderBarChart(containerId, items) {
        const host = $(containerId);
        clearNode(host);
        const maxVal = Math.max(1e-9, ...items.map(i => Number(i.value) || 0));
        items.forEach(item => {
            const val = Number(item.value) || 0;
            const pct = Math.max(val > 0 ? 3 : 0, Math.min(100, (val / maxVal) * 100));
            const row = el("div", "bar-row");
            row.appendChild(el("span", "bar-label", item.label));
            const track = el("div", "bar-track");
            const fill = el("div", "bar-fill" + (item.variant ? " " + item.variant : ""));
            fill.style.width = pct.toFixed(1) + "%";
            track.appendChild(fill);
            row.appendChild(track);
            row.appendChild(el("span", "bar-value", item.display));
            host.appendChild(row);
        });
    }

    /* ==================== TABS ==================== */
    function initTabs() {
        document.querySelectorAll(".tab-btn").forEach(btn => {
            btn.addEventListener("click", () => switchTab(btn.dataset.tab));
        });
        document.querySelectorAll("[data-jump-tab]").forEach(btn => {
            btn.addEventListener("click", () => switchTab(btn.dataset.jumpTab));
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
        if (tabId === "module1") {
            refreshCipherFiles();
        } else if (tabId === "module2") {
            refreshEmployees();
        } else if (tabId === "module4") {
            refreshTcpStatus();
            refreshLogs();
            startLogPolling();
        } else if (tabId === "module5") {
            refreshMulticast();
        } else if (tabId === "module6") {
            refreshCipherFiles();
            refreshRmiStatus();
            loadRmiLogs();
        } else if (tabId === "topic5") {
            refreshCipherFiles();
            updateBandwidthCalc();
        }
        if (tabId !== "module4") {
            stopLogPolling();
        }
    }

    /* ==================== MODULE 1: VIDEO CIPHER ==================== */
    async function refreshCipherFiles() {
        try {
            const data = await fetchJson(API_BASE + "/cipher/files");
            const files = data.files || [];
            state.sharedFiles = files;
            $("m1SharedDirLabel").textContent = data.sharedDataDir + " | Khối chia cố định: " + data.chunkSizeBytes + " byte";

            populateSelect("m1PackSource", files, f => f.category === "video" || f.category === "image" || f.category === "pdf",
                "sample_cinevault.mp4", true);
            populateSelect("m1DecodeSource", files, f => f.category === "vault", "sample_cinevault.vault", false);
            populateSelect("rmiVerifyFile", files, f => f.category === "vault" || f.category === "video",
                "sample_cinevault.vault", false);
            populateSelect("b6VaultFile", files, f => f.category === "vault", "sample_cinevault.vault", false);

            const body = $("m1FilesBody");
            clearNode(body);
            if (files.length === 0) {
                const tr = el("tr");
                const td = el("td", "muted", "Chưa có tệp nào trong shared_data.");
                td.colSpan = 5;
                tr.appendChild(td);
                body.appendChild(tr);
                return;
            }
            files.forEach(f => {
                const tr = el("tr");
                tr.appendChild(el("td", "mono", f.name));
                tr.appendChild(el("td", null, f.category));
                tr.appendChild(el("td", "num", formatBytes(f.sizeBytes) + " (" + f.sizeBytes + " B)"));
                tr.appendChild(el("td", "num", String(Math.ceil(f.sizeBytes / 100))));
                const actionTd = el("td");
                const dl = el("a", "btn btn-ghost btn-sm link-btn", "Tải về");
                dl.href = API_BASE + "/cipher/download/" + encodeURIComponent(f.name);
                actionTd.appendChild(dl);
                if (f.category === "video") {
                    const playBtn = el("button", "btn btn-ghost btn-sm", "Phát");
                    playBtn.type = "button";
                    playBtn.style.marginLeft = "6px";
                    playBtn.addEventListener("click", () => {
                        $("m1VideoWrap").classList.remove("hidden");
                        const player = $("m1VideoPlayer");
                        player.src = API_BASE + "/cipher/stream/" + encodeURIComponent(f.name) + "?t=" + Date.now();
                        player.load();
                    });
                    actionTd.appendChild(playBtn);
                }
                tr.appendChild(actionTd);
                body.appendChild(tr);
            });
        } catch (err) {
            setInlineStatus("m1PackStatus", err.message, true);
        }
    }

    function populateSelect(id, files, preferredFilter, preferredName, includeAllFallback) {
        const select = $(id);
        if (!select) return;
        const prev = select.value;
        clearNode(select);
        let list = files.filter(preferredFilter);
        if (list.length === 0 && includeAllFallback) {
            list = files;
        }
        if (list.length === 0) {
            const opt = el("option", null, "— Chưa có tệp phù hợp —");
            opt.value = "";
            select.appendChild(opt);
            return;
        }
        list.forEach(f => {
            const opt = el("option", null, f.name + " (" + formatBytes(f.sizeBytes) + ")");
            opt.value = f.name;
            select.appendChild(opt);
        });
        if (prev && list.some(f => f.name === prev)) {
            select.value = prev;
        } else if (preferredName && list.some(f => f.name === preferredName)) {
            select.value = preferredName;
        }
    }

    async function handleM1Upload() {
        const input = $("m1UploadInput");
        const file = input.files && input.files[0];
        if (!file) {
            setInlineStatus("m1UploadStatus", "Hãy chọn một tệp trước khi upload.", true);
            return;
        }
        const btn = $("btnM1Upload");
        btn.disabled = true;
        setInlineStatus("m1UploadStatus", "Đang tải lên " + file.name + "...", false);
        try {
            const res = await fetchJson(API_BASE + "/cipher/upload?fileName=" + encodeURIComponent(file.name), {
                method: "POST",
                headers: { "Content-Type": "application/octet-stream" },
                body: file
            });
            setInlineStatus("m1UploadStatus", "Đã tải lên " + res.fileName + " (" + formatBytes(res.sizeBytes) + ")", false);
            input.value = "";
            await refreshCipherFiles();
        } catch (err) {
            setInlineStatus("m1UploadStatus", err.message, true);
        } finally {
            btn.disabled = false;
        }
    }

    async function handleM1Pack() {
        const fileName = $("m1PackSource").value;
        if (!fileName) {
            setInlineStatus("m1PackStatus", "Hãy chọn tệp nguồn trong shared_data.", true);
            return;
        }
        const btn = $("btnM1Pack");
        btn.disabled = true;
        setInlineStatus("m1PackStatus", "Đang chia mảnh 100 byte và ghép...", false);
        try {
            const payload = {
                fileName: fileName,
                mode: $("m1PackMode").value,
                secretKey: $("m1PackKey").value,
                outputName: $("m1PackOutput").value.trim(),
                chunkStrategy: $("m1ChunkStrategy").value,
                sendTcpLog: $("m1AutoTcp").checked,
                broadcastMulticast: $("m1AutoMulticast").checked
            };
            const res = await fetchJson(API_BASE + "/cipher/pack", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(payload)
            });
            renderCipherReceipt("m1PackResult", res, true);
            setInlineStatus("m1PackStatus",
                "Hoàn tất " + res.totalParts + " mảnh / " + res.totalBytes + " B (" + res.elapsedMs + " ms)", false);
            await refreshCipherFiles();
            refreshTcpStatus();
        } catch (err) {
            setInlineStatus("m1PackStatus", err.message, true);
        } finally {
            btn.disabled = false;
        }
    }

    async function handleM1Decode() {
        const fileName = $("m1DecodeSource").value;
        if (!fileName) {
            setInlineStatus("m1DecodeStatus", "Hãy chọn tệp .vault trong shared_data.", true);
            return;
        }
        const btn = $("btnM1Decode");
        btn.disabled = true;
        setInlineStatus("m1DecodeStatus", "Đang xác thực RMI & giải mã...", false);
        try {
            const payload = {
                fileName: fileName,
                secretKey: $("m1DecodeKey").value,
                outputName: $("m1DecodeOutput").value.trim(),
                requireRmi: $("m1RequireRmi").checked
            };
            const res = await fetchJson(API_BASE + "/cipher/decode", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(payload)
            });
            renderCipherReceipt("m1DecodeResult", res, false);
            const streamUrl = res.streamUrl + "?t=" + Date.now();
            $("m1VideoWrap").classList.remove("hidden");
            const player = $("m1VideoPlayer");
            player.src = streamUrl;
            player.load();
            setInlineStatus("m1DecodeStatus",
                (res.rmiAuthorized ? "RMI OK → " : "") + "Đã giải mã " + res.outputFileName + " (" + res.elapsedMs + " ms)", false);
            await refreshCipherFiles();
            refreshRmiStatus();
        } catch (err) {
            setInlineStatus("m1DecodeStatus", err.message, true);
        } finally {
            btn.disabled = false;
        }
    }

    function renderCipherReceipt(hostId, res, isPack) {
        const box = $(hostId);
        clearNode(box);
        box.classList.remove("hidden", "is-ack", "is-nack");
        box.classList.add(res.completed ? "is-ack" : "is-nack");

        const head = el("div", "receipt-head");
        head.appendChild(el("span", "badge " + (res.completed ? "badge-success" : "badge-danger"),
            isPack ? (res.xorApplied ? "ĐÃ MÃ HÓA .VAULT" : "ĐÃ GHÉP NGUYÊN TRẠNG") : "ĐÃ GIẢI MÃ .MP4"));
        head.appendChild(el("span", "mono small", res.totalParts + " mảnh | " + res.totalBytes + " B | " + res.elapsedMs + " ms"));
        box.appendChild(head);

        const hashes = el("div", "receipt-hashes");
        const addKv = (label, val) => {
            const d = el("div");
            d.appendChild(el("span", "meta-label", label));
            d.appendChild(el("code", null, val));
            hashes.appendChild(d);
        };
        addKv("Tệp đầu ra", res.outputFileName);
        if (isPack) {
            addKv("Khớp kích thước nguồn", res.sizeMatchesSource ? "KHỚP 100%" : "LỆCH");
            addKv("Chiến lược / Tốc độ", (res.chunkStrategy || "—")
                + (res.throughputMBps ? " (" + res.throughputMBps + " MB/s)" : ""));
            addKv("MD5 (.vault)", res.vaultMd5 || "—");
            addKv("CRC32 (.vault)", res.vaultCrc32 || "—");
            if (res.tcpResult) {
                addKv("TCP :9999 Log", res.tcpResult.ok ? "ACK (" + res.tcpResult.roundTripMs + " ms)" : (res.tcpResult.error || "LỖI"));
            }
            if (res.multicastResult) {
                addKv("Multicast 230.0.0.1", res.multicastResult.ok ? "Đã phát 1 gói" : (res.multicastResult.error || "LỖI"));
            }
        } else {
            addKv("Xác thực RMI", res.rmiAuthorized ? res.rmiExactLog + " (" + res.rmiElapsedMs + " ms)" : "Bỏ qua");
            addKv("Khớp kích thước .vault", res.sizeMatchesInput ? "KHỚP 100%" : "LỆCH");
        }
        box.appendChild(hashes);

        const dlRow = el("div", "actions-row");
        dlRow.style.marginTop = "10px";
        const dl = el("a", "btn btn-ghost btn-sm link-btn", "Tải " + res.outputFileName);
        dl.href = res.downloadUrl;
        dlRow.appendChild(dl);
        box.appendChild(dlRow);

        if (res.logs && res.logs.length > 0) {
            const pre = el("pre", "code-line", res.logs.join("\n"));
            pre.style.marginTop = "10px";
            box.appendChild(pre);
        }
    }

    /* ==================== MODULE 2: EMPLOYEE CSV ==================== */
    async function refreshEmployees() {
        try {
            const data = await fetchJson(API_BASE + "/employees");
            $("m2Meta").textContent = data.csvPath + " | " + data.count + " bản ghi | " + formatBytes(data.fileSizeBytes);
            const badge = $("m2BomBadge");
            badge.className = "badge " + (data.hasBom ? "badge-success" : "badge-warn");
            badge.textContent = data.hasBom ? "UTF-8 BOM (EF BB BF)" : "CHƯA CÓ BOM";

            const body = $("m2TableBody");
            clearNode(body);
            const list = data.employees || [];
            if (list.length === 0) {
                const tr = el("tr");
                const td = el("td", "muted", "Chưa có nhân sự nào trong employee.csv.");
                td.colSpan = 4;
                tr.appendChild(td);
                body.appendChild(tr);
                return;
            }
            list.forEach(emp => {
                const tr = el("tr");
                tr.appendChild(el("td", "mono", emp.employeeId));
                tr.appendChild(el("td", null, emp.fullName));
                const roleTd = el("td");
                roleTd.appendChild(el("span", "badge badge-info", emp.role));
                tr.appendChild(roleTd);
                tr.appendChild(el("td", null, emp.shift));
                body.appendChild(tr);
            });
        } catch (err) {
            $("m2Meta").textContent = "Lỗi đọc employee.csv: " + err.message;
        }
    }

    async function handleM2AddForm(event) {
        event.preventDefault();
        const btn = $("btnM2Add");
        btn.disabled = true;
        try {
            const res = await fetchJson(API_BASE + "/employees", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({
                    employeeId: $("m2EmpId").value.trim(),
                    fullName: $("m2EmpName").value.trim(),
                    role: $("m2EmpRole").value,
                    shift: $("m2EmpShift").value.trim()
                })
            });
            showM2Log(res);
            $("m2EmpId").value = "";
            $("m2EmpName").value = "";
            $("m2EmpShift").value = "";
            setInlineStatus("m2AddStatus", "Đã ghi nối 1 bản ghi vào employee.csv", false);
            await refreshEmployees();
        } catch (err) {
            setInlineStatus("m2AddStatus", err.message, true);
        } finally {
            btn.disabled = false;
        }
    }

    async function handleM2AddRaw() {
        const rawLine = $("m2RawInput").value.trim();
        if (!rawLine) {
            setInlineStatus("m2AddStatus", "Hãy nhập ít nhất 1 dòng dữ liệu nhân sự.", true);
            return;
        }
        const btn = $("btnM2AddRaw");
        btn.disabled = true;
        try {
            const res = await fetchJson(API_BASE + "/employees", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ rawLine: rawLine })
            });
            showM2Log(res);
            $("m2RawInput").value = "";
            setInlineStatus("m2AddStatus", "Scanner đã xử lý & ghi " + res.addedCount + " bản ghi.", false);
            await refreshEmployees();
        } catch (err) {
            setInlineStatus("m2AddStatus", err.message, true);
        } finally {
            btn.disabled = false;
        }
    }

    function showM2Log(res) {
        const box = $("m2LogBox");
        box.classList.remove("hidden", "bad");
        box.classList.add("ok");
        box.textContent = (res.logs || []).join("\n");
    }

    /* ==================== MODULE 3: DOWNLOAD SLOTS ==================== */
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
        head.appendChild(left);
        head.appendChild(remaining);
        card.appendChild(head);

        const kpis = el("div", "kpi-strip");
        [
            ["Đã cấp / Mở", result.grantedCount + " / " + result.initialSlots],
            ["Từ chối", result.rejectedCount],
            ["Cấp vượt (Oversold)", result.oversoldCount],
            ["Lost Updates", result.lostUpdates],
            ["Thời gian", result.durationMs + " ms"],
            ["Số luồng thực thi", result.distinctWorkerThreads]
        ].forEach(([label, val]) => {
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
            chips.appendChild(el("span", i > result.initialSlots ? "slot-chip oversold" : "slot-chip", String(i)));
        }
        if (result.grantedCount > maxChips) {
            chips.appendChild(el("span", "slot-chip oversold", "+" + (result.grantedCount - maxChips)));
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

        [
            report.threadUnsynchronized,
            report.threadSynchronized,
            report.completableFutureUnsynchronized,
            report.completableFutureSynchronized
        ].forEach(r => {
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

    /* ==================== MODULE 4: TCP KEY & LIVE LOG ==================== */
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
            $("tcpHeaderLabel").textContent = "TCP — lỗi API";
        }
    }

    function updateSharedFilesDropdown(files) {
        const select = $("sharedFileSelect");
        const previous = select.value;
        clearNode(select);
        const def = el("option", null, "— Nhập thủ công hoặc chọn tệp từ máy —");
        def.value = "";
        select.appendChild(def);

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
        if (select.value) {
            $("tcpFileName").value = select.value;
            $("tcpSizeBytes").value = selectedOption.dataset.size || "0";
            $("tcpVaultMd5").value = "";
            $("tcpVaultCrc32").value = "";
            $("tcpVaultMd5").placeholder = "Server sẽ tự tính MD5 từ shared_data";
            $("tcpVaultCrc32").placeholder = "Server sẽ tự tính CRC32 từ shared_data";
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
            try {
                const buf = await file.arrayBuffer();
                const crc = computeCrc32Hex(new Uint8Array(buf));
                $("tcpVaultCrc32").value = crc;
                setInlineStatus("tcpSendStatus", "Đã đọc tệp cục bộ: " + formatBytes(file.size) + " | CRC32: " + crc, false);
            } catch (err) {
                setInlineStatus("tcpSendStatus", err.message, true);
            }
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
            setInlineStatus("tcpSendStatus",
                result.acknowledged
                    ? "Server đã xác nhận ACK (" + result.roundTripMs + " ms)."
                    : (result.errorMessage || "Server trả về NACK."),
                !result.acknowledged);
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
            if (stickBottom) term.scrollTop = term.scrollHeight;
        } catch (err) {
            $("logFileMeta").textContent = "Không đọc được server_log.txt: " + err.message;
        }
    }

    async function clearDemoLogs() {
        if (!window.confirm("Xóa toàn bộ nội dung server_log.txt để reset demo?")) return;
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
        if (!$("liveLogAuto").checked || state.activeTab !== "module4") return;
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

    /* ==================== MODULE 5: MULTICAST ==================== */
    async function refreshMulticast() {
        try {
            const statusRaw = await tcpCommand("MC_STATUS");
            const logsRaw = await tcpCommand("MC_LOGS");
            renderMcStatus(statusRaw);
            renderMcLogs(logsRaw);
        } catch (err) {
            $("mcHeaderDot").className = "dot dot-bad";
            $("mcStatusBadge").className = "badge badge-danger";
            $("mcStatusBadge").textContent = "LỖI KẾT NỐI TCP :9095";
        }
    }

    async function runMcCmd(cmd) {
        await tcpCommand(cmd);
        await refreshMulticast();
    }

    async function sendMulticast() {
        const msg = $("mcMessage").value.trim() || "PHIM MOI: Teaser_4K.vault da san sang giai ma!";
        const raw = await tcpCommand("MC_SEND|" + msg);
        const firstLine = raw.split("\n")[0] || "";
        const kv = parseKv(firstLine);
        const box = $("mcLastResult");
        box.classList.remove("hidden", "bad");
        if (firstLine.startsWith("OK|MC_SENT")) {
            box.classList.add("ok");
            box.textContent = "Đã phát " + kv.packets + " DatagramPacket (" + kv.bytes + " bytes) tới "
                + kv.group + " trong " + kv.durationMs + " ms — \"" + kv.message + "\"";
        } else {
            box.classList.add("bad");
            box.textContent = raw;
        }
        await refreshMulticast();
    }

    function renderMcStatus(raw) {
        const lines = raw.split("\n");
        const head = parseKv(lines[0] || "");
        const running = head.running === "true";
        $("mcHeaderDot").className = "dot " + (running ? "dot-ok" : "dot-warn");
        $("mcHeaderLabel").textContent = "Multicast " + (head.group || "230.0.0.1") + ":" + (head.port || "4446")
            + (running ? " (ON)" : " (OFF)");

        const badge = $("mcStatusBadge");
        badge.className = "badge " + (running ? "badge-success" : "badge-warn");
        badge.textContent = running ? "ĐANG LẮNG NGHE (" + (head.group || "230.0.0.1") + ":" + (head.port || "4446") + ")" : "ĐÃ DỪNG";

        const grid = $("mcNodesGrid");
        clearNode(grid);
        lines.filter(l => l.startsWith("NODE|")).forEach(l => {
            const parts = l.split("|");
            const kv = parseKv(l);
            const active = kv.listening === "true";
            const card = el("div", "node-card" + (active ? " is-active" : ""));
            const top = el("div", "node-top");
            top.appendChild(el("strong", null, parts[1] || "Node"));
            top.appendChild(el("span", "badge " + (active ? "badge-success" : "badge-warn"), active ? "LISTENING" : "STOPPED"));
            card.appendChild(top);
            const stats = el("div", "node-stats");
            const s1 = el("span", null, "Đã nhận: ");
            s1.appendChild(el("strong", null, kv.received || "0"));
            const s2 = el("span", null, "Tổng: ");
            s2.appendChild(el("strong", null, (kv.bytes || "0") + " B"));
            stats.appendChild(s1);
            stats.appendChild(s2);
            card.appendChild(stats);
            grid.appendChild(card);
        });
    }

    function renderMcLogs(raw) {
        const body = $("mcLogsBody");
        clearNode(body);
        const logLines = raw.split("\n").filter(l => l.startsWith("LOG|"));
        if (logLines.length === 0) {
            const tr = el("tr");
            const td = el("td", "muted", "Chưa có thông điệp nào được nhận.");
            td.colSpan = 6;
            tr.appendChild(td);
            body.appendChild(tr);
            return;
        }
        logLines.forEach(l => {
            const p = l.split("|");
            const tr = el("tr");
            tr.appendChild(el("td", "mono", p[1] || ""));
            tr.appendChild(el("td", "mono", p[2] || ""));
            tr.appendChild(el("td", "mono", p[3] || ""));
            tr.appendChild(el("td", "mono", p[4] || ""));
            tr.appendChild(el("td", "mono", (p[5] || "").replace("from=", "")));
            tr.appendChild(el("td", null, p.slice(6).join("|")));
            body.appendChild(tr);
        });
    }

    /* ==================== MODULE 6: JAVA RMI ==================== */
    async function refreshRmiStatus() {
        try {
            const raw = await tcpCommand("RMI_STATUS");
            const kv = parseKv(raw.split("\n")[0] || "");
            const connected = kv.connected === "true";
            $("rmiHeaderDot").className = "dot " + (connected ? "dot-ok" : "dot-warn");
            $("rmiHeaderLabel").textContent = "RMI :" + (kv.endpoint ? kv.endpoint.split(":")[1] || "1099" : "1099")
                + (connected ? " (OK)" : " (Wait)");

            const badge = $("rmiStatusBadge");
            badge.className = "badge " + (connected ? "badge-success" : "badge-warn");
            badge.textContent = connected
                ? "SẴN SÀNG (" + kv.endpoint + ") | Calls: " + (kv.calls || "0")
                : "CHƯA KẾT NỐI (" + (kv.endpoint || "127.0.0.1:1099") + ")";
        } catch (err) {
            $("rmiHeaderDot").className = "dot dot-bad";
            $("rmiStatusBadge").className = "badge badge-danger";
            $("rmiStatusBadge").textContent = "LỖI KẾT NỐI RMI";
        }
    }

    async function callRmiHello() {
        const raw = await tcpCommand("RMI_HELLO");
        const box = $("rmiHelloResult");
        box.classList.remove("hidden", "ok", "bad");
        box.classList.add(raw.startsWith("OK|RMI_HELLO") ? "ok" : "bad");
        box.textContent = raw;
        await refreshRmiStatus();
        await loadRmiLogs();
    }

    async function callRmiVerify() {
        const fileName = $("rmiVerifyFile").value || "sample_cinevault.vault";
        const chunkSize = Number($("rmiVerifyChunkSize").value) || 65536;
        const btn = $("btnRmiVerify");
        btn.disabled = true;
        setInlineStatus("rmiVerifyStatus", "Đang chia chunk và gọi verifyVideoHash song song...", false);
        try {
            const raw = await tcpCommand("RMI_VERIFY|" + fileName + "|" + chunkSize);
            const lines = raw.split("\n");
            const head = parseKv(lines[0] || "");
            const box = $("rmiVerifyResult");
            box.classList.remove("hidden", "ok", "bad");
            const ok = lines[0].startsWith("OK|RMI_VERIFY") && head.allMatched === "true";
            box.classList.add(ok ? "ok" : "bad");
            box.textContent = lines[0].startsWith("OK|RMI_VERIFY")
                ? "File: " + head.file + " (" + head.fileBytes + " B) | Chunks: " + head.chunks
                  + " | Workers: " + head.workers + " | Khớp SHA-256: " + head.allMatched
                  + " | Thời gian: " + head.elapsedMs + " ms\nSHA-256 toàn tệp: " + head.fullSha256
                  + "\n" + lines.slice(1, 6).join("\n")
                  + (lines.length > 6 ? "\n... (+" + (lines.length - 6) + " chunk khác)" : "")
                : raw;
            setInlineStatus("rmiVerifyStatus", ok ? "Toàn vẹn 100% (" + head.elapsedMs + " ms)" : "Kiểm tra thất bại", !ok);
            await refreshRmiStatus();
            await loadRmiLogs();
        } catch (err) {
            setInlineStatus("rmiVerifyStatus", err.message, true);
        } finally {
            btn.disabled = false;
        }
    }

    async function loadRmiLogs() {
        const raw = await tcpCommand("RMI_LOGS");
        const box = $("rmiLogsBox");
        clearNode(box);
        const logs = raw.split("\n").filter(l => l.startsWith("LOG|")).map(l => l.slice(4));
        if (logs.length === 0) {
            box.appendChild(el("div", "log-empty", "Chưa có log RMI."));
            return;
        }
        logs.forEach(line => {
            const cls = line.includes("Server đã được gọi từ xa") ? "ok"
                : (line.includes("verifyVideoHash") ? "raw" : "other");
            box.appendChild(el("div", "log-line " + cls, line));
        });
    }

    async function sendRawM56Command() {
        const cmd = $("m56RawCmd").value.trim();
        if (!cmd) return;
        const raw = await tcpCommand(cmd);
        $("m56RawOutput").textContent = raw;
    }

    /* ==================== TAB 7: TOPIC 5 BENCHMARKS ==================== */
    async function runBench1() {
        const btn = $("btnRunBench1");
        btn.disabled = true;
        setInlineStatus("b1Status", "Đang chạy FormatBenchmark trên JVM...", false);
        try {
            const res = await fetchJson(API_BASE + "/benchmarks/format", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({
                    recordCount: Number($("b1Records").value),
                    warmupRuns: Number($("b1Warmup").value),
                    measuredRuns: Number($("b1Runs").value)
                })
            });
            $("b1Result").classList.remove("hidden");
            const body = $("b1TableBody");
            clearNode(body);

            const order = ["csv", "json", "xml"];
            const sizeItems = [];
            const timeItems = [];
            order.forEach((key, idx) => {
                const m = res.metrics[key];
                if (!m) return;
                const tr = el("tr");
                tr.appendChild(el("td", null, m.label));
                tr.appendChild(el("td", "num", String(m.fileBytes)));
                tr.appendChild(el("td", "num", formatNum(m.fileKb, 2)));
                tr.appendChild(el("td", "num", formatNum(m.minMs, 3)));
                tr.appendChild(el("td", "num", formatNum(m.medianMs, 3)));
                tr.appendChild(el("td", "num", formatNum(m.maxMs, 3)));
                const okTd = el("td");
                okTd.appendChild(el("span", "badge " + (m.dataMatched ? "badge-success" : "badge-danger"),
                    m.dataMatched ? "100%" : "LỆCH"));
                tr.appendChild(okTd);
                body.appendChild(tr);

                const variant = idx === 0 ? "ok" : (idx === 1 ? "alt" : "");
                sizeItems.push({ label: m.label, value: m.fileKb, display: formatNum(m.fileKb, 1) + " KB", variant });
                timeItems.push({ label: m.label, value: m.medianMs, display: formatNum(m.medianMs, 2) + " ms", variant });
            });
            renderBarChart("b1SizeChart", sizeItems);
            renderBarChart("b1TimeChart", timeItems);
            setInlineStatus("b1Status", "Xong (" + res.recordCount + " bản ghi | Java " + res.environment.javaVersion + ")", false);
        } catch (err) {
            setInlineStatus("b1Status", err.message, true);
        } finally {
            btn.disabled = false;
        }
    }

    async function runBench6() {
        const vaultFileName = $("b6VaultFile").value;
        if (!vaultFileName) {
            setInlineStatus("b6Status", "Chưa có tệp .vault trong shared_data.", true);
            return;
        }
        const btn = $("btnRunBench6");
        btn.disabled = true;
        setInlineStatus("b6Status", "Đang chạy GzipBatchBenchmark trên " + vaultFileName + "...", false);
        try {
            const res = await fetchJson(API_BASE + "/benchmarks/gzip-batch", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({
                    vaultFileName: vaultFileName,
                    warmupRuns: Number($("b6Warmup").value),
                    measuredRuns: Number($("b6Runs").value)
                })
            });
            $("b6Result").classList.remove("hidden");
            const gz = res.gzipMetrics;
            const io = res.batchIoMetrics;
            const body = $("b6TableBody");
            clearNode(body);

            [
                ["Tệp gốc (.vault)", gz.originalBytes + " B (" + formatNum(gz.originalKb, 2) + " KB)"],
                ["Sau nén GZIP (.gz)", gz.compressedBytes + " B (" + formatNum(gz.compressedKb, 2) + " KB)"],
                ["Chênh lệch / Tỷ lệ nén", (gz.deltaBytes >= 0 ? "+" : "") + gz.deltaBytes + " B ("
                    + (gz.sizeRatioPercent != null ? formatNum(gz.sizeRatioPercent, 2) + "%" : "N/A") + ")"],
                ["Trung vị nén GZIP", formatNum(gz.compressTiming.medianMs, 3) + " ms"],
                ["Trung vị giải nén GZIP", formatNum(gz.decompressTiming.medianMs, 3) + " ms"],
                ["FileOutputStream trực tiếp (100B)", formatNum(io.directTiming.medianMs, 3) + " ms"],
                ["BufferedOutputStream (" + io.bufferSizeBytes + "B)", formatNum(io.bufferedTiming.medianMs, 3) + " ms"],
                ["Hệ số tăng tốc Batch I/O", io.speedupRatio != null ? formatNum(io.speedupRatio, 2) + "x" : "N/A"],
                ["Khớp từng byte (Files.mismatch == -1)", (gz.roundTripByteMatched && io.outputsByteMatched) ? "KHỚP 100%" : "LỆCH"]
            ].forEach(([k, v]) => {
                const tr = el("tr");
                tr.appendChild(el("td", null, k));
                tr.appendChild(el("td", "num", v));
                body.appendChild(tr);
            });

            renderBarChart("b6TimeChart", [
                { label: "FileOutputStream", value: io.directTiming.medianMs, display: formatNum(io.directTiming.medianMs, 2) + " ms", variant: "bad" },
                { label: "BufferedOutputStream", value: io.bufferedTiming.medianMs, display: formatNum(io.bufferedTiming.medianMs, 2) + " ms", variant: "ok" }
            ]);
            setInlineStatus("b6Status", "Hoàn tất trên " + res.vaultFileName + " (Java " + res.environment.javaVersion + ")", false);
        } catch (err) {
            setInlineStatus("b6Status", err.message, true);
        } finally {
            btn.disabled = false;
        }
    }

    function updateBandwidthCalc() {
        const n = Math.max(1, Number($("bwNodes").value) || 1);
        const payload = Math.max(1, Number($("bwPayload").value) || 44);
        const mcBytes = payload + 28;        // 1 UDP+IP packet
        const tcpBytes = n * (payload + 40); // N TCP+IP packets
        const savingPct = ((tcpBytes - mcBytes) / tcpBytes) * 100;
        $("bwSavingText").textContent = n > 1
            ? "Tiết kiệm " + savingPct.toFixed(1) + "% (" + (tcpBytes / mcBytes).toFixed(1) + "× ít dữ liệu phát từ Server)"
            : "0% (N = 1 máy trạm)";
        renderBarChart("bwChart", [
            { label: "UDP Multicast (1 gói)", value: mcBytes, display: formatBytes(mcBytes), variant: "ok" },
            { label: "TCP Unicast (" + n + " gói)", value: tcpBytes, display: formatBytes(tcpBytes), variant: "bad" }
        ]);
    }

    /* ==================== INIT ==================== */
    function init() {
        initTabs();

        // Module 1
        $("btnM1RefreshFiles").addEventListener("click", refreshCipherFiles);
        $("btnM1Upload").addEventListener("click", handleM1Upload);
        $("btnM1Pack").addEventListener("click", handleM1Pack);
        $("btnM1Decode").addEventListener("click", handleM1Decode);

        // Module 2
        $("m2EmployeeForm").addEventListener("submit", handleM2AddForm);
        $("btnM2AddRaw").addEventListener("click", handleM2AddRaw);
        $("btnM2Refresh").addEventListener("click", refreshEmployees);

        // Module 3
        $("btnRunUnsync").addEventListener("click", () => runSingleSimulation("UNSYNCHRONIZED"));
        $("btnRunSync").addEventListener("click", () => runSingleSimulation("SYNCHRONIZED"));
        $("btnRunCompare").addEventListener("click", runComparison);

        // Module 4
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

        // Module 5
        $("btnMcStart").addEventListener("click", () => runMcCmd("MC_START"));
        $("btnMcStop").addEventListener("click", () => runMcCmd("MC_STOP"));
        $("btnMcRefresh").addEventListener("click", refreshMulticast);
        $("btnMcClear").addEventListener("click", () => runMcCmd("MC_CLEAR"));
        $("btnMcSend").addEventListener("click", sendMulticast);

        // Module 6
        $("btnRmiHello").addEventListener("click", callRmiHello);
        $("btnRmiRefresh").addEventListener("click", refreshRmiStatus);
        $("btnRmiLoadLogs").addEventListener("click", loadRmiLogs);
        $("btnRmiClear").addEventListener("click", async () => {
            await tcpCommand("RMI_CLEAR");
            await loadRmiLogs();
            await refreshRmiStatus();
        });
        $("btnRmiVerify").addEventListener("click", callRmiVerify);
        $("btnM56RawSend").addEventListener("click", sendRawM56Command);

        // Tab 7
        $("btnRunBench1").addEventListener("click", runBench1);
        $("btnRunBench6").addEventListener("click", runBench6);
        $("bwNodes").addEventListener("input", updateBandwidthCalc);
        $("bwPayload").addEventListener("input", updateBandwidthCalc);

        // Initial load
        refreshCipherFiles();
        refreshTcpStatus();
        refreshMulticast();
        refreshRmiStatus();
        updateBandwidthCalc();
    }

    if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", init);
    } else {
        init();
    }
})();
