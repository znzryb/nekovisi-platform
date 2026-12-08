package com.contesthelper.model;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.time.LocalDateTime;
import java.util.*;


@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Entity
@Table(name = "seats"
, uniqueConstraints = {
        @UniqueConstraint(name = "uq_room_id_label", columnNames = {"room_id", "label"}),
        @UniqueConstraint(name = "uq_seats_xy", columnNames = {"room_id", "x", "y"})
    }
)
public class Seat {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "room_id", nullable = false)
    private Long roomId;

    /** @Deprecated 自 2026-09-28 座位表重构起，label 字段不再写入/读取；保留仅为兼容。
     *  新前端 UI 用 (x,y) 渲染成 col_letter(x) + y (例如 (1,1)→"A1")。*/
    @Deprecated
    @Column(name = "label", length = 50, nullable = false)
    private String label;

    /** @Deprecated 自 2026-09-28 座位表重构起，sort_order 不再使用；用 (y,x) 排序替代。*/
    @Deprecated
    @Column(name = "sort_order", nullable = false)
    private Integer sortOrder = 0;

    /** 平面 X 坐标（>=0, <=9999）。*/
    @Column(name = "x", nullable = false)
    private Integer x = 0;

    /** 平面 Y 坐标（>=0, <=9999）。*/
    @Column(name = "y", nullable = false)
    private Integer y = 0;

    /** 用户拖拽生成的座位序号（正整数，NULL 表示"占位但未编号"）。
     *  数据库层用部分唯一约束 uq_seats_seat_no (WHERE seat_no IS NOT NULL)。*/
    @Column(name = "seat_no")
    private Integer seatNo;

    /** 是否故障禁用（true 时保留物理坐标与编号，但自动排座与手动调座均禁止落座）。*/
    @Builder.Default
    @Column(name = "disabled", nullable = false)
    private Boolean disabled = false;

    /** 故障禁用原因（可选，如「黑屏未亮」「屏幕竖线坏条」）。*/
    @Column(name = "disabled_reason", length = 200)
    private String disabledReason;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    public boolean isDisabled() {
        return Boolean.TRUE.equals(disabled);
    }

}