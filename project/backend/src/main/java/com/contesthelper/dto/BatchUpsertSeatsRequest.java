package com.contesthelper.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;
import java.util.ArrayList;
import java.util.List;

/**
 * 批量 upsert 座位请求体。
 *
 * 设计：方案 A——画布上每个座位都立即 DB。
 * 前端只需把所有变更 (创建/编号/清编号/故障禁用) 一次性发到本端点。
 *
 * items 中每个元素：
 * - (x, y) 唯一标识一个座位
 * - seatNo：要设置的座位号；null 或与 clearSeatNo=true 时表示清空
 * - clearSeatNo=true 时强制把 seatNo 设为 null（用于"清编号"操作）
 * - disabled：可选，是否故障禁用（null 表示保留原状/新建默认 false）
 * - disabledReason：可选，故障原因
 */
@Data
public class BatchUpsertSeatsRequest {
    /**
     * 元素级 @NotNull 不能省：Bean Validation 规范里**级联校验会跳过 null 元素**，
     * 所以 {@code {"items":[null]}} 里的 null 不会触发任何约束，直接穿透到
     * SeatsController:58 的 {@code it.getX()} → NPE → 500。
     * 字段初始化器 {@code = new ArrayList<>()} 保留：漏传 items 应当等价于"没有变更"，
     * 而 @NotEmpty 已经把空列表拒掉，两条路径都安全。
     */
    @NotEmpty(message = "items 不能为空")
    @Valid
    private List<@NotNull(message = "items 里不能有 null 元素") Item> items = new ArrayList<>();

    @Data
    public static class Item {
        @Min(value = -9999, message = "x 必须 >= -9999")
        private int x;
        @Min(value = -9999, message = "y 必须 >= -9999")
        private int y;
        /** 座位号；与 clearSeatNo 互斥。null 表示使用 seatNo=null（清编号）。*/
        private Integer seatNo;
        /** 显式标记"清编号"。true → 忽略 seatNo，强制清空。*/
        private Boolean clearSeatNo;
        /** 可选：是否故障禁用（null 不改动现有值，新建默认 false）。*/
        private Boolean disabled;
        /** 可选：故障禁用原因（最多 200 字）。*/
        @Size(max = 200, message = "故障原因不能超过 200 字")
        private String disabledReason;
    }
}
