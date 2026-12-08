package com.contesthelper.controller;

import com.contesthelper.model.LiveTrackerRoomVolunteer;
import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.model.LiveTrackerTask;
import com.contesthelper.service.LiveTrackerRuleEngine;
import com.contesthelper.service.LiveTrackerService;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 实时榜单跟踪与现场派发任务 REST API（含 OneBot v11 入站回调）。
 */
@RestController
@RequestMapping("/api/live-tracker")
public class LiveTrackerController {

    private final LiveTrackerService trackerService;

    public LiveTrackerController(LiveTrackerService trackerService) {
        this.trackerService = trackerService;
    }

    /** 返回内置规则预设与默认机器人配置（供新建会话 / 一键套用预设使用）。 */
    @GetMapping("/presets")
    public Map<String, Object> getPresets() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("freshmen_2026_rules", LiveTrackerRuleEngine.defaultFreshmen2026Rules());
        out.put("default_bot_config", LiveTrackerRuleEngine.defaultBotConfig());
        return out;
    }

    @GetMapping("/sessions")
    public List<LiveTrackerSession> listSessions() {
        return trackerService.listSessions();
    }

    @PostMapping("/sessions")
    public LiveTrackerSession createSession(@RequestBody Map<String, Object> body) {
        return trackerService.createSession(body);
    }

    @GetMapping("/sessions/{id}")
    public Map<String, Object> getSessionState(@PathVariable Long id) {
        return trackerService.getSessionState(id);
    }

    @PutMapping("/sessions/{id}")
    public LiveTrackerSession updateSession(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        return trackerService.updateSession(id, body);
    }

    @DeleteMapping("/sessions/{id}")
    public ResponseEntity<Void> deleteSession(@PathVariable Long id) {
        trackerService.deleteSession(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/sessions/{id}/sync")
    public Map<String, Object> syncSession(@PathVariable Long id) {
        return trackerService.syncSession(id, false);
    }

    @PostMapping("/sessions/{id}/emergency-stop")
    public LiveTrackerSession emergencyStop(@PathVariable Long id) {
        return trackerService.emergencyStop(id);
    }

    @PostMapping("/sessions/{id}/resume")
    public LiveTrackerSession resume(@PathVariable Long id,
                                     @RequestParam(name = "auto_refresh", defaultValue = "true") boolean autoRefresh) {
        return trackerService.resumeFromEmergencyStop(id, autoRefresh);
    }

    @PostMapping("/sessions/{id}/reset-tasks")
    public Map<String, Object> resetTasks(@PathVariable Long id,
                                          @RequestParam(name = "re_evaluate", defaultValue = "false") boolean reEvaluate) {
        return trackerService.resetTasks(id, reEvaluate);
    }

    @PostMapping("/sessions/{id}/tasks/{taskId}/action")
    public LiveTrackerTask taskAction(@PathVariable Long id,
                                      @PathVariable Long taskId,
                                      @RequestBody Map<String, Object> body) {
        String action = body.get("action") == null ? "" : String.valueOf(body.get("action"));
        String actor = body.get("actor") == null ? "管理员" : String.valueOf(body.get("actor"));
        String actorQq = body.get("actor_qq") == null ? null : String.valueOf(body.get("actor_qq"));
        return trackerService.applyTaskAction(id, taskId, action, actor, actorQq);
    }

    @PostMapping("/sessions/{id}/tasks/{taskId}/push")
    public Map<String, Object> retryPush(@PathVariable Long id,
                                         @PathVariable Long taskId,
                                         @RequestParam(name = "use_test_group", defaultValue = "false") boolean useTestGroup) {
        return trackerService.retryTaskPush(id, taskId, useTestGroup);
    }

    @GetMapping("/sessions/{id}/bot-status")
    public Map<String, Object> botStatus(@PathVariable Long id) {
        return trackerService.getBotStatusAndGroups(id);
    }

    @PostMapping("/sessions/{id}/test-notify")
    public Map<String, Object> testNotify(@PathVariable Long id,
                                          @RequestBody(required = false) Map<String, Object> body) {
        return trackerService.sendTestNotification(id, body == null ? Map.of() : body);
    }

    @PostMapping("/sessions/{id}/replay-push")
    public Map<String, Object> replayPush(@PathVariable Long id,
                                          @RequestBody Map<String, Object> body) {
        return trackerService.pushReplaySample(id, body);
    }

    @PostMapping("/sessions/{id}/replay-advance")
    public Map<String, Object> replayAdvance(@PathVariable Long id,
                                             @RequestBody Map<String, Object> body) {
        int cursorSec = body.get("cursor_sec") instanceof Number n ? n.intValue() : 0;
        return trackerService.advanceReplay(id, cursorSec);
    }

    @PostMapping("/sessions/{id}/seat-map")
    public Map<String, Object> importSeatMapJson(@PathVariable Long id,
                                                 @RequestBody Map<String, Object> body) {
        return trackerService.importSeatMapFromPayload(id, body);
    }

    @PostMapping(value = "/sessions/{id}/seat-map/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> importSeatMapFile(@PathVariable Long id,
                                                 @RequestPart("file") MultipartFile file) throws IOException {
        return trackerService.importSeatMapFromFile(id, file.getOriginalFilename(), file.getBytes());
    }

    @DeleteMapping("/sessions/{id}/seat-map")
    public Map<String, Object> clearSeatMap(@PathVariable Long id) {
        return trackerService.clearSeatMap(id);
    }

    @PostMapping("/sessions/{id}/simulate-reply")
    public Map<String, Object> simulateReply(@PathVariable Long id,
                                             @RequestBody Map<String, Object> body) {
        return trackerService.simulateInboundCommand(id, body);
    }

    // ==================== 机房值守志愿者绑定 ====================

    @GetMapping("/sessions/{id}/room-volunteers")
    public List<LiveTrackerRoomVolunteer> listRoomVolunteers(@PathVariable Long id) {
        return trackerService.listRoomVolunteers(id);
    }

    @PostMapping("/sessions/{id}/room-volunteers")
    public Map<String, Object> upsertRoomVolunteers(@PathVariable Long id,
                                                    @RequestBody Map<String, Object> body) {
        return trackerService.upsertRoomVolunteers(id, body);
    }

    @DeleteMapping("/sessions/{id}/room-volunteers/{volunteerId}")
    public Map<String, Object> deleteRoomVolunteer(@PathVariable Long id,
                                                   @PathVariable Long volunteerId) {
        return trackerService.deleteRoomVolunteer(id, volunteerId);
    }

    @DeleteMapping("/sessions/{id}/room-volunteers")
    public Map<String, Object> clearRoomVolunteers(@PathVariable Long id) {
        return trackerService.clearRoomVolunteers(id);
    }

    @GetMapping("/sessions/{id}/export")
    public ResponseEntity<byte[]> exportTasks(@PathVariable Long id,
                                              @RequestParam(name = "format", defaultValue = "xlsx") String format) {
        LiveTrackerSession s = trackerService.getSession(id);
        String safeName = (s.getTitle() == null ? "live-tracker" : s.getTitle())
                .replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        if ("csv".equalsIgnoreCase(format)) {
            byte[] bytes = trackerService.exportTasksCsv(id);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(new MediaType("text", "csv", StandardCharsets.UTF_8));
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(safeName + "_派发记录.csv", StandardCharsets.UTF_8).build());
            return ResponseEntity.ok().headers(headers).body(bytes);
        }
        byte[] bytes = trackerService.exportTasksExcel(id);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(safeName + "_派发记录.xlsx", StandardCharsets.UTF_8).build());
        return ResponseEntity.ok().headers(headers).body(bytes);
    }

    // ==================== OneBot v11 HTTP Post 入站事件上报 ====================

    @PostMapping("/onebot/webhook")
    public Map<String, Object> onebotWebhookGlobal(
            @RequestBody(required = false) byte[] rawBody,
            @RequestHeader(value = "X-Signature", required = false) String xSignature,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(value = "secret", required = false) String querySecret) {
        return trackerService.handleOneBotWebhook(null, rawBody, xSignature, authorization, querySecret);
    }

    @PostMapping("/onebot/webhook/{sessionId}")
    public Map<String, Object> onebotWebhookBySession(
            @PathVariable Long sessionId,
            @RequestBody(required = false) byte[] rawBody,
            @RequestHeader(value = "X-Signature", required = false) String xSignature,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(value = "secret", required = false) String querySecret) {
        return trackerService.handleOneBotWebhook(sessionId, rawBody, xSignature, authorization, querySecret);
    }
}
