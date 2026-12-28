package com.scv.posture.domain.user.repository;

import com.scv.posture.domain.user.entity.UserConfig;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface UserConfigRepository extends JpaRepository<UserConfig, Long> {

    // # userId로 사용자 설정 조회
    Optional<UserConfig> findByUserId(String userId);

    // # userId 존재 여부 확인
    boolean existsByUserId(String userId);

    // # userId로 사용자 설정 삭제
    void deleteByUserId(String userId);
}
