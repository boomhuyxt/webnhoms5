package com.mycompany.webnhoms5.resources;

import com.cinevault.core.DownloadSlotSyncService;
import com.cinevault.core.DownloadSlotSyncService.ComparisonReport;
import com.cinevault.core.DownloadSlotSyncService.SimulationMode;
import com.cinevault.core.DownloadSlotSyncService.SimulationResult;
import com.cinevault.core.DownloadSlotSyncService.SlotAllocationEvent;
import jakarta.json.Json;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonException;
import jakarta.json.JsonNumber;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.json.JsonReader;
import jakarta.json.JsonValue;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.StringReader;

/**
 * REST API cho Module 3: Mô phỏng tranh chấp suất tải giới hạn (Download Slots)
 * và so sánh {@code Thread} vs {@code CompletableFuture}.
 */
@Path("slots")
@Produces(MediaType.APPLICATION_JSON)
public class DownloadSlotResource {

    @GET
    @Path("info")
    public Response getInfo() {
        JsonArrayBuilder modes = Json.createArrayBuilder();
        for (SimulationMode mode : SimulationMode.values()) {
            modes.add(Json.createObjectBuilder()
                    .add("id", mode.name())
                    .add("label", mode.getDisplayName())
                    .add("synchronizedEnabled", mode.isSynchronizedEnabled())
                    .add("asyncEnabled", mode.isAsyncEnabled()));
        }

        JsonObject payload = Json.createObjectBuilder()
                .add("defaultInitialSlots", DownloadSlotSyncService.DEFAULT_INITIAL_SLOTS)
                .add("defaultRequesterCount", DownloadSlotSyncService.DEFAULT_REQUESTER_COUNT)
                .add("defaultDelayMillis", DownloadSlotSyncService.DEFAULT_DELAY_MILLIS)
                .add("defaultPoolSize", DownloadSlotSyncService.DEFAULT_POOL_SIZE)
                .add("modes", modes)
                .build();
        return Response.ok(payload).build();
    }

    @POST
    @Path("simulate")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response simulate(String body) {
        try {
            JsonObject req = parseJsonObject(body);
            SimulationMode mode = SimulationMode.fromString(
                    readString(req, "mode", SimulationMode.SYNCHRONIZED.name()));
            int initialSlots = readInt(req, "initialSlots", DownloadSlotSyncService.DEFAULT_INITIAL_SLOTS);
            int requesterCount = readInt(req, "requesterCount", DownloadSlotSyncService.DEFAULT_REQUESTER_COUNT);
            long delayMillis = readLong(req, "delayMillis", DownloadSlotSyncService.DEFAULT_DELAY_MILLIS);
            int poolSize = readInt(req, "poolSize", DownloadSlotSyncService.DEFAULT_POOL_SIZE);

            SimulationResult result = DownloadSlotSyncService.runSimulation(
                    mode, initialSlots, requesterCount, delayMillis, poolSize);
            return Response.ok(toJson(result, true)).build();
        } catch (IllegalArgumentException | JsonException e) {
            return badRequest(e.getMessage());
        }
    }

    @POST
    @Path("compare")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response compare(String body) {
        try {
            JsonObject req = parseJsonObject(body);
            int initialSlots = readInt(req, "initialSlots", DownloadSlotSyncService.DEFAULT_INITIAL_SLOTS);
            int requesterCount = readInt(req, "requesterCount", DownloadSlotSyncService.DEFAULT_REQUESTER_COUNT);
            long delayMillis = readLong(req, "delayMillis", DownloadSlotSyncService.DEFAULT_DELAY_MILLIS);
            int poolSize = readInt(req, "poolSize", DownloadSlotSyncService.DEFAULT_POOL_SIZE);

            ComparisonReport report = DownloadSlotSyncService.compareAllModes(
                    initialSlots, requesterCount, delayMillis, poolSize);

            JsonObject json = Json.createObjectBuilder()
                    .add("initialSlots", report.initialSlots())
                    .add("requesterCount", report.requesterCount())
                    .add("delayMillis", report.delayMillis())
                    .add("poolSize", report.poolSize())
                    .add("summaryNote", report.summaryNote())
                    .add("threadUnsynchronized", toJson(report.threadUnsynchronized(), true))
                    .add("threadSynchronized", toJson(report.threadSynchronized(), true))
                    .add("completableFutureUnsynchronized", toJson(report.completableFutureUnsynchronized(), true))
                    .add("completableFutureSynchronized", toJson(report.completableFutureSynchronized(), true))
                    .build();
            return Response.ok(json).build();
        } catch (IllegalArgumentException | JsonException e) {
            return badRequest(e.getMessage());
        }
    }

    private static JsonObject toJson(SimulationResult r, boolean includeEvents) {
        JsonObjectBuilder builder = Json.createObjectBuilder()
                .add("mode", r.mode().name())
                .add("modeLabel", r.mode().getDisplayName())
                .add("synchronizedEnabled", r.mode().isSynchronizedEnabled())
                .add("asyncEnabled", r.mode().isAsyncEnabled())
                .add("initialSlots", r.initialSlots())
                .add("requesterCount", r.requesterCount())
                .add("delayMillis", r.delayMillis())
                .add("poolSize", r.poolSize())
                .add("finalRemainingSlots", r.finalRemainingSlots())
                .add("expectedRemainingSlots", r.expectedRemainingSlots())
                .add("grantedCount", r.grantedCount())
                .add("rejectedCount", r.rejectedCount())
                .add("oversoldCount", r.oversoldCount())
                .add("lostUpdates", r.lostUpdates())
                .add("raceConditionDetected", r.raceConditionDetected())
                .add("distinctWorkerThreads", r.distinctWorkerThreads())
                .add("durationMs", r.durationMs())
                .add("throughputReqPerSec", r.throughputReqPerSec());

        if (includeEvents) {
            JsonArrayBuilder events = Json.createArrayBuilder();
            for (SlotAllocationEvent event : r.events()) {
                events.add(Json.createObjectBuilder()
                        .add("workerId", event.workerId())
                        .add("workerName", event.workerName())
                        .add("threadName", event.threadName())
                        .add("granted", event.granted())
                        .add("observedBefore", event.observedBefore())
                        .add("valueAfter", event.valueAfter())
                        .add("elapsedMs", event.elapsedMs())
                        .add("note", event.note()));
            }
            builder.add("events", events);
        }
        return builder.build();
    }

    static JsonObject parseJsonObject(String body) {
        if (body == null || body.isBlank()) {
            return Json.createObjectBuilder().build();
        }
        try (JsonReader reader = Json.createReader(new StringReader(body))) {
            return reader.readObject();
        }
    }

    static String readString(JsonObject obj, String key, String defaultValue) {
        if (!obj.containsKey(key) || obj.isNull(key)) {
            return defaultValue;
        }
        JsonValue val = obj.get(key);
        if (val.getValueType() == JsonValue.ValueType.STRING) {
            return obj.getString(key).trim();
        }
        return val.toString().trim();
    }

    static boolean readBoolean(JsonObject obj, String key, boolean defaultValue) {
        if (!obj.containsKey(key) || obj.isNull(key)) {
            return defaultValue;
        }
        JsonValue val = obj.get(key);
        if (val.getValueType() == JsonValue.ValueType.TRUE) {
            return true;
        }
        if (val.getValueType() == JsonValue.ValueType.FALSE) {
            return false;
        }
        return Boolean.parseBoolean(readString(obj, key, Boolean.toString(defaultValue)));
    }

    private static int readInt(JsonObject obj, String key, int defaultValue) {
        if (!obj.containsKey(key) || obj.isNull(key)) {
            return defaultValue;
        }
        JsonValue val = obj.get(key);
        if (val.getValueType() == JsonValue.ValueType.NUMBER) {
            return ((JsonNumber) val).intValueExact();
        }
        return Integer.parseInt(obj.getString(key).trim());
    }

    private static long readLong(JsonObject obj, String key, long defaultValue) {
        if (!obj.containsKey(key) || obj.isNull(key)) {
            return defaultValue;
        }
        JsonValue val = obj.get(key);
        if (val.getValueType() == JsonValue.ValueType.NUMBER) {
            return ((JsonNumber) val).longValueExact();
        }
        return Long.parseLong(obj.getString(key).trim());
    }

    private static Response badRequest(String message) {
        JsonObject err = Json.createObjectBuilder()
                .add("error", message != null ? message : "Yêu cầu không hợp lệ")
                .build();
        return Response.status(Response.Status.BAD_REQUEST).entity(err).build();
    }
}
