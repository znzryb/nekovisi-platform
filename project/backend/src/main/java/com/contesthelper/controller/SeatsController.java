package com.contesthelper.controller;

import com.contesthelper.dto.*;
import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Room;
import com.contesthelper.model.Seat;
import com.contesthelper.repository.RoomRepository;
import com.contesthelper.repository.SeatRepository;
import com.contesthelper.service.SeatService;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;

/**
 * 座位 REST 端点（Excel 画布）。
 *
 * 设计要点：
 * - 保留 RoomsController 中的 POST /api/rooms/{id}/seats 旧端点（兼容 label/sortOrder 旧前端）
 * - 新端点见 docs/设计/2026-09-28-座位表重构-Excel画布/02-API.md
 */
@RestController
@RequestMapping("/api")
public class SeatsController {

    private final SeatService seatService;
    private final SeatRepository seats;
    private final RoomRepository rooms;

    @Autowired
    public SeatsController(SeatService seatService, SeatRepository seats, RoomRepository rooms) {
        this.seatService = seatService;
        this.seats = seats;
        this.rooms = rooms;
    }

    // ───────── 矩形批量建座位 ─────────

    /**
     * POST /api/rooms/{roomId}/seats/grid
     * @return { "created": [seat], "skipped": [{"x":,"y":}] }
     */
    /**
     * POST /api/rooms/{roomId}/seats/batch-upsert
     *
     * 批量 upsert 座位：
     * - 已存在 (x,y) → 更新 seat_no
     * - 不存在 → 创建
     * - 同房间内 seat_no 冲突 → 跳过并返回 skipped
     *
     * 设计：方案 A——画布上每个座位都立即 DB（无暂存态）。
     */
    @PostMapping("/rooms/{roomId}/seats/batch-upsert")
    public java.util.Map<String, Object> batchUpsert(@PathVariable Long roomId,
                                                     @Valid @RequestBody BatchUpsertSeatsRequest data) {
        List<SeatService.SeatUpsertItem> items = data.getItems().stream()
                .map(it -> new SeatService.SeatUpsertItem(
                        it.getX(),
                        it.getY(),
                        it.getClearSeatNo() != null && it.getClearSeatNo() ? null : it.getSeatNo(),
                        it.getDisabled(),
                        it.getDisabledReason()))
                .toList();
        SeatService.BatchUpsertResult r = seatService.batchUpsert(roomId, items);
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("created", toSeatResponseList(r.created()));
        out.put("updated", toSeatResponseList(r.updated()));
        out.put("skipped", r.skipped().stream().map(s -> {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("id", s.id());
            m.put("x", s.x());
            m.put("y", s.y());
            m.put("reason", s.reason());
            return m;
        }).toList());
        return out;
    }

    @PostMapping("/rooms/{roomId}/seats/grid")
    public java.util.Map<String, Object> createGrid(@PathVariable Long roomId,
                                                   @Valid @RequestBody GridCreateRequest data) {
        Room room = rooms.findById(roomId)
                .orElseThrow(() -> ApiException.notFound("机房不存在"));
        SeatService.GridCreateResult r = seatService.gridCreate(
                roomId, data.getX1(), data.getY1(), data.getX2(), data.getY2());
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("created", toSeatResponseList(r.created()));
        out.put("skipped", r.skipped().stream().map(xy -> {
            java.util.Map<String, Integer> m = new java.util.LinkedHashMap<>();
            m.put("x", xy[0]);
            m.put("y", xy[1]);
            return m;
        }).toList());
        return out;
    }

    // ───────── 单点建座位 ─────────

    /**
     * POST /api/rooms/{roomId}/seats/single
     */
    @PostMapping("/rooms/{roomId}/seats/single")
    public java.util.Map<String, Object> createSingle(@PathVariable Long roomId,
                                                     @Valid @RequestBody SingleCreateRequest data) {
        if (!rooms.existsById(roomId)) {
            throw ApiException.notFound("机房不存在");
        }
        Seat seat = seatService.singleCreate(roomId, data.getX(), data.getY());
        return java.util.Map.of("seat", toSeatResponse(seat));
    }

    // ───────── 单座位更新/删除 ─────────

    /**
     * PATCH /api/seats/{seatId}
     */
    @PatchMapping("/seats/{seatId}")
    public java.util.Map<String, Object> patch(@PathVariable Long seatId,
                                              @Valid @RequestBody SeatPatchRequest data) {
        Seat updated = seatService.patch(
                seatId,
                data.getX(),
                data.getY(),
                data.getSeatNo(),
                data.getClearSeatNo(),
                data.getDisabled(),
                data.getDisabledReason());
        return java.util.Map.of("seat", toSeatResponse(updated));
    }

    /**
     * DELETE /api/seats/{seatId}
     */
    @DeleteMapping("/seats/{seatId}")
    public java.util.Map<String, Object> delete(@PathVariable Long seatId) {
        seatService.delete(seatId);
        return java.util.Map.of("ok", true);
    }

    // ───────── 房间级批量操作 ─────────

    /**
     * POST /api/rooms/{roomId}/seats/clear
     */
    @PostMapping("/rooms/{roomId}/seats/clear")
    public java.util.Map<String, Object> clearRoom(@PathVariable Long roomId) {
        if (!rooms.existsById(roomId)) {
            throw ApiException.notFound("机房不存在");
        }
        int deleted = seatService.clearRoom(roomId);
        return java.util.Map.of("deleted", deleted);
    }

    // ───────── 拖拽编号 ─────────

    /**
     * POST /api/seats/assign-number-range
     */
    @PostMapping("/seats/assign-number-range")
    public java.util.Map<String, Object> assignNumberRange(@Valid @RequestBody AssignNumberRangeRequest data) {
        SeatService.AssignNumberResult r = seatService.assignNumberRange(
                data.getRoomId(),
                data.getX1(), data.getY1(), data.getX2(), data.getY2(),
                data.getDirection(), data.getStartNo(), data.getAsc());
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("assigned", toSeatResponseList(r.assigned()));
        out.put("skipped", r.skipped().stream().map(s -> {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("id", s.id());
            m.put("x", s.x());
            m.put("y", s.y());
            m.put("reason", s.reason());
            return m;
        }).toList());
        return out;
    }

    /**
     * POST /api/seats/clear-number
     */
    @PostMapping("/seats/clear-number")
    public java.util.Map<String, Object> clearNumber(@Valid @RequestBody ClearNumberRequest data) {
        int cleared = seatService.clearNumber(data.getSeatIds());
        return java.util.Map.of("cleared", cleared);
    }

    /**
     * POST /api/seats/set-disabled — 批量设置/取消座位故障禁用状态
     */
    @PostMapping("/seats/set-disabled")
    public java.util.Map<String, Object> setDisabled(@Valid @RequestBody SetSeatsDisabledRequest data) {
        List<Seat> updated = seatService.setDisabledBatch(
                data.getSeatIds(),
                Boolean.TRUE.equals(data.getDisabled()),
                data.getDisabledReason());
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("updated", toSeatResponseList(updated));
        out.put("count", updated.size());
        return out;
    }

    // ───────── 内部：Seat → SeatResponse ─────────

    private SeatResponse toSeatResponse(Seat s) {
        SeatResponse r = new SeatResponse();
        r.setId(s.getId());
        r.setRoomId(s.getRoomId());
        r.setLabel(s.getLabel());
        r.setSortOrder(s.getSortOrder());
        r.setX(s.getX());
        r.setY(s.getY());
        r.setSeatNo(s.getSeatNo());
        r.setDisabled(s.isDisabled());
        r.setDisabledReason(s.getDisabledReason());
        return r;
    }

    private List<SeatResponse> toSeatResponseList(List<Seat> list) {
        List<SeatResponse> out = new ArrayList<>(list.size());
        for (Seat s : list) {
            out.add(toSeatResponse(s));
        }
        return out;
    }
}