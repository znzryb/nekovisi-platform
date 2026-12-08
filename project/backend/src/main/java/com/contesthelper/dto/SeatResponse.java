package com.contesthelper.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Data
public class SeatResponse {
    private Long id;
    private Long roomId;
    /** @Deprecated 字段保留但前端不再使用；按 (x,y) 渲染为 col_letter(x)+y。*/
    @Deprecated
    private String label;
    /** @Deprecated sort_order 不再写入；保留仅为兼容。*/
    @Deprecated
    private Integer sortOrder;
    /** 平面 X 坐标。*/
    private Integer x;
    /** 平面 Y 坐标。*/
    private Integer y;
    /** 用户编号（NULL=未编号）。*/
    private Integer seatNo;
    /** 是否故障禁用（排座时自动跳过）。*/
    private boolean disabled;
    /** 故障禁用原因（可选）。*/
    private String disabledReason;
}