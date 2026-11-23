import math
import time

class EMAFilter:
    """
    지수 이동 평균(Exponential Moving Average, EMA) 기반 좌표 필터.
    S_t = alpha * X_t + (1 - alpha) * S_{t-1}
    - alpha 값이 클수록(1.0에 가까움): 반응 속도 빠름, 지연(Lag) 최소, 스무딩 효과 감소
    - alpha 값이 작을수록(0.0에 가까움): 부드러움 극대화, 노이즈/떨림 억제, 약간의 지연 발생
    """
    def __init__(self, alpha=0.7):
        if not (0.0 < alpha <= 1.0):
            raise ValueError("alpha는 0.0 초과 1.0 이하여야 합니다.")
        self.alpha = float(alpha)
        self.prev = None

    def reset(self):
        """이전 좌표 버퍼 초기화 (추적 끊김 또는 재진입 시 호출)"""
        self.prev = None

    def filter(self, val):
        """
        단일 숫자 또는 n차원 좌표 튜플/리스트 (x, y) 또는 (x, y, z) 스무딩
        """
        if self.prev is None:
            if isinstance(val, (tuple, list)):
                self.prev = tuple(float(x) for x in val)
            else:
                self.prev = float(val)
            return self.prev

        if isinstance(val, (tuple, list)):
            if len(self.prev) != len(val):
                self.prev = tuple(float(x) for x in val)
                return self.prev
            smoothed = tuple(
                self.alpha * float(c) + (1.0 - self.alpha) * p
                for c, p in zip(val, self.prev)
            )
            self.prev = smoothed
            return smoothed
        else:
            smoothed = self.alpha * float(val) + (1.0 - self.alpha) * self.prev
            self.prev = smoothed
            return smoothed


class OneEuroFilter:
    """
    1€ 필터 (One Euro Filter) - 단일 신호용
    움직임 속도(Derivative)에 따라 차단 주파수(Cutoff Frequency)를 동적으로 조절하여
    정지 시에는 떨림(Jitter)을 강력히 잡고, 빠른 움직임 시에는 지연(Lag) 없이 추종함.
    """
    def __init__(self, min_cutoff=1.2, beta=0.05, d_cutoff=1.0):
        self.min_cutoff = float(min_cutoff)
        self.beta = float(beta)
        self.d_cutoff = float(d_cutoff)
        self.x_prev = None
        self.dx_prev = None
        self.t_prev = None

    def reset(self):
        self.x_prev = None
        self.dx_prev = None
        self.t_prev = None

    def _smoothing_factor(self, t_e, cutoff):
        r = 2.0 * math.pi * cutoff * t_e
        return r / (r + 1.0)

    def filter(self, x, timestamp=None):
        if timestamp is None:
            timestamp = time.monotonic()

        x = float(x)
        if self.x_prev is None or self.t_prev is None:
            self.x_prev = x
            self.dx_prev = 0.0
            self.t_prev = timestamp
            return x

        t_e = timestamp - self.t_prev
        if t_e <= 1e-5:
            self.t_prev = timestamp
            return self.x_prev

        # 1. 속도(미분값) 계산 및 스무딩
        dx = (x - self.x_prev) / t_e
        a_d = self._smoothing_factor(t_e, self.d_cutoff)
        dx_hat = a_d * dx + (1.0 - a_d) * self.dx_prev

        # 2. 속도에 비례하는 가변 차단 주파수 계산
        cutoff = self.min_cutoff + self.beta * abs(dx_hat)
        a = self._smoothing_factor(t_e, cutoff)

        # 3. 위치 스무딩
        x_hat = a * x + (1.0 - a) * self.x_prev

        self.x_prev = x_hat
        self.dx_prev = dx_hat
        self.t_prev = timestamp
        return x_hat


class PointOneEuroFilter:
    """
    1€ 필터를 다차원 좌표 (x, y) 또는 (x, y, z)에 적용하는 래퍼 클래스
    """
    def __init__(self, min_cutoff=1.2, beta=0.05, d_cutoff=1.0):
        self.min_cutoff = min_cutoff
        self.beta = beta
        self.d_cutoff = d_cutoff
        self.filters = []

    def reset(self):
        for f in self.filters:
            f.reset()
        self.filters.clear()

    def filter(self, point, timestamp=None):
        if isinstance(point, (int, float)):
            if not self.filters:
                self.filters = [OneEuroFilter(self.min_cutoff, self.beta, self.d_cutoff)]
            return self.filters[0].filter(point, timestamp)

        if len(self.filters) != len(point):
            self.filters = [
                OneEuroFilter(self.min_cutoff, self.beta, self.d_cutoff)
                for _ in range(len(point))
            ]
        return tuple(f.filter(val, timestamp) for f, val in zip(self.filters, point))


class LandmarkFilter:
    """
    포즈 및 페이스메시 핵심 랜드마크를 총괄 관리하는 독립 스무딩 필터 모듈.
    - 지원 알고리즘: 'EMA' (기본값) 또는 'ONE_EURO'
    - 개별 랜드마크별 버퍼 격리 관리
    - 추적 끊김/이탈 시 reset() 지원
    """
    def __init__(
        self,
        method="EMA",
        alpha=0.7,
        min_cutoff=1.2,
        beta=0.05,
        d_cutoff=1.0
    ):
        self.method = method.upper()
        self.alpha = float(alpha)
        self.min_cutoff = float(min_cutoff)
        self.beta = float(beta)
        self.d_cutoff = float(d_cutoff)
        self.filters = {}

    def reset(self):
        """추적 끊김 또는 화면 이탈 발생 시 필터 내부 버퍼를 완전 초기화"""
        for f in self.filters.values():
            f.reset()
        self.filters.clear()

    def set_alpha(self, alpha):
        """런타임 중 평활화 계수(alpha) 실시간 튜닝 지원"""
        self.alpha = float(alpha)
        for f in self.filters.values():
            if isinstance(f, EMAFilter):
                f.alpha = self.alpha

    def filter_point(self, name, point, timestamp=None):
        """
        단일 랜드마크(name)의 2D/3D 좌표 (x, y) 또는 (x, y, z)를 입력받아 스무딩된 좌표 반환
        """
        if name not in self.filters:
            if self.method == "ONE_EURO":
                self.filters[name] = PointOneEuroFilter(
                    min_cutoff=self.min_cutoff,
                    beta=self.beta,
                    d_cutoff=self.d_cutoff
                )
            else:
                self.filters[name] = EMAFilter(alpha=self.alpha)

        if self.method == "ONE_EURO":
            return self.filters[name].filter(point, timestamp)
        else:
            return self.filters[name].filter(point)

    def filter_dict(self, points_dict, timestamp=None):
        """
        딕셔너리 형태의 여러 랜드마크 {name: (x, y, ...)}를 일괄 스무딩
        """
        return {
            name: self.filter_point(name, pt, timestamp)
            for name, pt in points_dict.items()
        }
