package com.contesthelper.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** POST /api/seats/set-disabled — 批量设置/取消座位故障禁用状态 */
@Data
public class SetSeatsDisabledRequest {
    @NotEmpty(message = "seat_ids 不能为空")
    private List<@NotNull(message = "seat_ids 不能包含 null") Long> seatIds = new ArrayList<>();

    @NotNull(message = "disabled 不能为空")
    private Boolean disabled;

    @Size(max = 200, message = "故障原因不能超过 200 字")
    private String disabledReason;
}
