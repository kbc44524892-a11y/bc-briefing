# 외부 통신 공용 모듈 (구글 API · 업데이트 확인 · AI 호출이 모두 이 세션을 사용)
#
# 일부 기관망에서는 새 TCP 연결의 일부가 응답 없이 버려진다. 윈도우 기본 동작은 그 연결 하나를
# 21초 동안 기다리다 [WinError 10060]으로 끝내므로, 연결 대기는 짧게 잡고 새 연결로 다시 시도한다.
from __future__ import annotations

import json
import socket
import ssl
import threading
import time
from typing import Any

import requests
import urllib3.util.connection as _urllib3_conn
from requests.adapters import HTTPAdapter
from urllib3.util.retry import Retry

CONNECT_TIMEOUT = 2.5
READ_TIMEOUT = 15.0
DEFAULT_TIMEOUT = (CONNECT_TIMEOUT, READ_TIMEOUT)
CONNECT_RETRIES = 6
# 방화벽이 유휴 연결을 조용히 끊는 경우가 있어, 오래 쉰 연결은 재사용하지 않고 새로 연다.
IDLE_RECYCLE_SEC = 45.0

_SESSION_LOCK = threading.Lock()
_SESSION: requests.Session | None = None
_LAST_USED = 0.0


class AppError(RuntimeError):
    """화면에 그대로 보여 줄 수 있는 한국어 오류."""

    code = "error"
    retryable = False


class NetworkError(AppError):
    code = "network"
    retryable = True


class AuthRequiredError(AppError):
    code = "auth"


class ApiError(AppError):
    code = "api"

    def __init__(self, message: str, status: int = 0) -> None:
        super().__init__(message)
        self.status = status
        self.retryable = status == 429 or status >= 500


def _has_ipv4_route() -> bool:
    """실제 패킷을 보내지 않고 IPv4 바깥 경로가 있는지만 확인."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 53))
        return True
    except OSError:
        return False
    finally:
        s.close()


def _gai_family() -> socket.AddressFamily:
    """IPv4 경로가 있으면 IPv4만 사용(IPv6가 막힌 망에서의 지연 방지), 없으면 시스템 기본값."""
    return socket.AF_INET if _has_ipv4_route() else socket.AF_UNSPEC


_urllib3_conn.allowed_gai_family = _gai_family


def _build_ssl_context() -> ssl.SSLContext:
    """윈도우 인증서 저장소 + certifi를 함께 신뢰(기관 보안장비 인증서 환경 대응)."""
    ctx = ssl.create_default_context()
    try:
        import certifi

        ctx.load_verify_locations(cafile=certifi.where())
    except Exception:
        pass
    return ctx


class RetryAdapter(HTTPAdapter):
    def __init__(self) -> None:
        super().__init__(
            pool_connections=8,
            pool_maxsize=8,
            max_retries=Retry(
                total=CONNECT_RETRIES + 2,
                connect=CONNECT_RETRIES,
                read=1,
                status=2,
                other=0,
                redirect=5,
                status_forcelist=(429, 500, 502, 503, 504),
                # POST(새 일정·할 일 등록)는 중복 등록을 막기 위해 연결 실패일 때만 재시도된다.
                allowed_methods=frozenset({"GET", "HEAD", "PUT", "PATCH", "DELETE"}),
                backoff_factor=0.2,
                backoff_max=3,
                raise_on_status=False,
            ),
        )

    def init_poolmanager(self, *args: Any, **kwargs: Any) -> None:
        kwargs["ssl_context"] = _build_ssl_context()
        super().init_poolmanager(*args, **kwargs)

    def proxy_manager_for(self, proxy: str, **kwargs: Any):
        kwargs["ssl_context"] = _build_ssl_context()
        return super().proxy_manager_for(proxy, **kwargs)

    def send(self, request, stream=False, timeout=None, **kwargs: Any):  # type: ignore[override]
        return super().send(request, stream=stream, timeout=timeout or DEFAULT_TIMEOUT, **kwargs)


def new_session() -> requests.Session:
    # requests는 환경 변수와 윈도우 시스템 프록시 설정을 자동으로 읽는다(trust_env 기본값).
    s = requests.Session()
    s.mount("https://", RetryAdapter())
    return s


def get_session() -> requests.Session:
    global _SESSION, _LAST_USED
    with _SESSION_LOCK:
        now = time.monotonic()
        if _SESSION is None or now - _LAST_USED > IDLE_RECYCLE_SEC:
            _SESSION = new_session()
        _LAST_USED = now
        return _SESSION


def request(method: str, url: str, **kwargs: Any) -> requests.Response:
    """공용 세션으로 요청. 연결 계열 실패는 NetworkError로 통일."""
    try:
        return get_session().request(method, url, **kwargs)
    except requests.exceptions.SSLError as e:
        raise NetworkError("보안 연결(인증서) 확인에 실패했습니다. PC 날짜와 보안 프로그램 설정을 확인해 주세요.") from e
    except requests.exceptions.ProxyError as e:
        raise NetworkError("프록시 서버에 연결하지 못했습니다. 윈도우 프록시 설정을 확인해 주세요.") from e
    except (requests.exceptions.ConnectionError, requests.exceptions.Timeout) as e:
        raise NetworkError("서버에 연결하지 못했습니다. 인터넷 연결을 확인한 뒤 다시 시도해 주세요.") from e
    except (requests.exceptions.ChunkedEncodingError, requests.exceptions.ContentDecodingError) as e:
        raise NetworkError("데이터를 받는 중 연결이 끊어졌습니다. 다시 시도해 주세요.") from e


def error_detail(resp: requests.Response) -> str:
    """구글 계열 API 오류 응답에서 사유만 짧게 추출."""
    try:
        err = json.loads(resp.text).get("error") or {}
        if isinstance(err, dict):
            msg = str(err.get("message") or "").strip()
            status = str(err.get("status") or "").strip()
            return (f"{status}: {msg}" if status and msg else msg or status)[:120]
        return str(err)[:120]
    except Exception:
        return ""
