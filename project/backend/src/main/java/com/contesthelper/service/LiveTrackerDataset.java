package com.contesthelper.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * 实时追踪与历史时间轴回放的统一标准化数据集（原子写入 session-{id}/dataset.json）。
 * 后端用于规则计算与重判比对，前端用于 60fps 时间轴拖拽与动态榜单渲染。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record LiveTrackerDataset(
        String contestName,
        String sourceType,
        int durationSec,
        int penaltyTime,
        String startedAt,
        boolean frozen,
        Integer contestTimeSec,
        String syncedAt,
        List<ProblemItem> problems,
        List<TeamItem> teams,
        List<SubmissionItem> submissions,
        List<RoomLayoutItem> rooms
) {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProblemItem(
            String id,
            String label,
            String name,
            String color
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TeamItem(
            String id,
            String name,
            String displayName,
            String org,
            String group,
            boolean starred,
            boolean hidden,
            Long roomId,
            String roomName,
            Long seatId,
            Integer seatNo,
            Integer seatX,
            Integer seatY,
            String locationText
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SubmissionItem(
            String id,
            String teamId,
            String problemId,
            int timeSec,
            String verdict,
            boolean solved,
            boolean penalty
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RoomLayoutItem(
            Long roomId,
            String roomName,
            List<RoomSeatItem> seats,
            List<RoomSeatAssignItem> assignments
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RoomSeatItem(
            Long id,
            int x,
            int y,
            Integer seatNo,
            boolean disabled,
            String disabledReason
    ) {
        public RoomSeatItem(Long id, int x, int y, Integer seatNo) {
            this(id, x, y, seatNo, false, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RoomSeatAssignItem(
            Long seatId,
            String teamId,
            String teamName,
            String locationText
    ) {
    }
}
