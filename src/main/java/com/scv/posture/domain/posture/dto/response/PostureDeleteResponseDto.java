package com.scv.posture.domain.posture.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PostureDeleteResponseDto {

    private String status;
    private String message;
    private Integer deletedCount;
    private Integer deletedMinutes;

    public static PostureDeleteResponseDto success(int deletedCount, int deletedMinutes) {
        return PostureDeleteResponseDto.builder()
                .status("SUCCESS")
                .message("최근 " + deletedMinutes + "분 동안의 자세 기록 " + deletedCount + "건이 삭제되었습니다.")
                .deletedCount(deletedCount)
                .deletedMinutes(deletedMinutes)
                .build();
    }
}
