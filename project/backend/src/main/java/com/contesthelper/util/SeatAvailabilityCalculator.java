package com.contesthelper.util;

import com.contesthelper.model.Seat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 机房可用性元信息计算（与 RoomResponse.fromSeatSelections + SeatAssignmentService.assignSeatsForContest 共用同一规则）。
 *
 * 抽成工具类以便单元测试 + 避免三处算法漂移。三处调用方：
 * - ContestsController.getSeatAssignments：每个 room group 携带 available 元信息给前端 SeatAssignmentTab
 * - RoomResponse.fromSeatSelections：GET /api/rooms/{id} 返回 assignable + issue 字段
 * - SeatAssignmentService.assignSeatsForContest：分配前扫描所有机房，跳过不可分配机房
 *
 * 返回的 assignable_issue 字段：
 * - empty:               机房没有任何座位
 * - no_numbers:          有座位但都没编号
 * - duplicate_numbers:   存在重号（Excel 填充语义下重号允许，但不允许参与比赛分配）
 * - all_disabled:        所有已编号座位均已故障禁用
 */
public final class SeatAvailabilityCalculator {

    private SeatAvailabilityCalculator() {}

    /**
     * 从 Seat 实体列表计算机房可用性。
     */
    public static AvailabilityResult compute(List<Seat> seats) {
        return computeFromExtractors(seats, Seat::getSeatNo, Seat::isDisabled, seats == null ? 0 : seats.size());
    }

    /**
     * 从任意带编号字段的对象列表计算机房可用性（兼容旧 3 参签名，默认均未禁用）。
     */
    public static <T> AvailabilityResult computeGeneric(List<T> items, Function<T, Integer> noFn, int sizeOverride) {
        return computeFromExtractors(items, noFn, item -> false, items == null ? sizeOverride : items.size());
    }

    /**
     * 从任意带编号与禁用字段的对象列表计算机房可用性。
     */
    public static <T> AvailabilityResult computeGeneric(List<T> items,
                                                        Function<T, Integer> noFn,
                                                        Predicate<T> disabledFn,
                                                        int sizeOverride) {
        return computeFromExtractors(items, noFn, disabledFn, items == null ? sizeOverride : items.size());
    }

    private static <T> AvailabilityResult computeFromExtractors(List<T> items,
                                                                Function<T, Integer> noFn,
                                                                Predicate<T> disabledFn,
                                                                int totalSeats) {
        if (items == null || items.isEmpty()) {
            if (totalSeats == 0) return AvailabilityResult.empty();
            return AvailabilityResult.empty();
        }
        Map<String, Integer> countMap = new HashMap<>(items.size());
        int numbered = 0;
        int disabledCount = 0;
        int disabledPositiveNumbered = 0;
        int usableCount = 0;
        for (T item : items) {
            boolean isDisabled = disabledFn != null && disabledFn.test(item);
            if (isDisabled) {
                disabledCount++;
            }
            Integer no = noFn.apply(item);
            if (no != null) {
                numbered++;
                countMap.merge(no.toString(), 1, Integer::sum);
                if (no > 0) {
                    if (isDisabled) {
                        disabledPositiveNumbered++;
                    } else {
                        usableCount++;
                    }
                }
            }
        }
        boolean dup = false;
        for (int c : countMap.values()) {
            if (c > 1) { dup = true; break; }
        }
        if (numbered == 0) {
            return new AvailabilityResult(false, 0, disabledCount, 0, dup, "no_numbers");
        }
        if (dup) {
            return new AvailabilityResult(false, numbered, disabledCount, usableCount, dup, "duplicate_numbers");
        }
        if (usableCount == 0) {
            return new AvailabilityResult(false, numbered, disabledCount, 0, false,
                    disabledPositiveNumbered > 0 ? "all_disabled" : "no_numbers");
        }
        return new AvailabilityResult(true, numbered, disabledCount, usableCount, false, null);
    }

    /** 可用性结果 POJO（不可变） */
    public static final class AvailabilityResult {
        public final boolean assignable;
        public final int numberedCount;
        public final int disabledCount;
        public final int usableCount;
        public final boolean hasDuplicateNumbers;
        /** null / "empty" / "no_numbers" / "duplicate_numbers" / "all_disabled" */
        public final String assignableIssue;

        private AvailabilityResult(boolean assignable,
                                   int numberedCount,
                                   int disabledCount,
                                   int usableCount,
                                   boolean dup,
                                   String issue) {
            this.assignable = assignable;
            this.numberedCount = numberedCount;
            this.disabledCount = disabledCount;
            this.usableCount = usableCount;
            this.hasDuplicateNumbers = dup;
            this.assignableIssue = issue;
        }

        public static AvailabilityResult empty() {
            return new AvailabilityResult(false, 0, 0, 0, false, "empty");
        }
    }
}
