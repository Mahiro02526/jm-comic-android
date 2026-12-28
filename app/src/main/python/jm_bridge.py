"""Small, JSON-based boundary between Kotlin and embedded Python.

All Kotlin -> Python calls go through ``invoke(operation, payload_json)``
which dispatches to an allow-listed handler.  Every handler returns a
``str`` that can be parsed as JSON on the Kotlin side.
"""

import importlib.util
import ipaddress
import json
import os
import platform
import re
import threading


_DOMAIN_RE = re.compile(
    r"^(?=.{1,253}$)(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\.)+[a-zA-Z]{2,63}$"
)


def _is_valid_public_domain(domain: str) -> bool:
    """Allow only syntactically valid public DNS hostnames (no IPs or local hosts)."""
    if not isinstance(domain, str):
        return False
    host = domain.strip().lower()
    if not host or not _DOMAIN_RE.match(host):
        return False
    if host == "localhost" or host.endswith((".local", ".localhost", ".internal", ".lan")):
        return False
    try:
        ipaddress.ip_address(host)
        return False
    except ValueError:
        return True


def _safe_path_component(value: str, name: str = "path") -> str:
    """Ensure a single path segment contains no traversal or separators."""
    s = str(value or "").strip()
    if not s or s in (".", "..") or "/" in s or "\\" in s or "\x00" in s or ".." in s:
        raise ValueError(f"Invalid {name}")
    return s


def _safe_join(base_dir: str, *parts: str) -> str:
    """Join sanitized path components and assert the result remains within base_dir."""
    base_real = os.path.realpath(base_dir)
    safe_parts = [_safe_path_component(p) for p in parts]
    target_real = os.path.realpath(os.path.join(base_real, *safe_parts))
    if os.path.commonpath([base_real, target_real]) != base_real or target_real == base_real:
        raise ValueError("Path escapes base directory")
    return target_real


# ---------------------------------------------------------------------------
# Module-level state for the jmcomic client.
# Persisted across calls so the user stays logged in.
# ---------------------------------------------------------------------------
_jm_option = None   # JmOption instance
_jm_client = None   # JmApiClient / JmHtmlClient instance
_username = None    # str -- stored locally because JmApiClient.login() doesn't set _username
_user_info = {}     # dict -- user info captured from the login response
_best_domain = None  # str -- best API domain picked by test_domains(), applied to all clients
_image_cdn = None    # str -- preferred image CDN domain (if configured)
_proxy_url = None    # str -- optional user-configured HTTP/SOCKS5 proxy URL
_routing_mode = "auto"  # auto | direct | proxy_all | split_api_proxy | split_img_proxy | manual
_doh_enabled = False
_doh_url = "https://cloudflare-dns.com/dns-query"
_http2_enabled = True
_doh_cache = {}      # {(endpoint, host): (ip_str, expires_ts)}
_doh_session = None  # persistent curl_cffi.requests.Session for DoH lookups
_fallback_domains = []  # healthy probed API domains ordered by latency
_doh_lock = threading.Lock()
_state_lock = threading.RLock()


_PROXY_RE = re.compile(r"^(https?|socks5h?)://[^\s]+$", re.IGNORECASE)
_DOH_URL_RE = re.compile(r"^https://[^\s]+$", re.IGNORECASE)
_IMAGE_CDN_HOST_RE = re.compile(r"^cdn-msp\d*\.(?:jmapi|jmdanjon|18comic|jmcomic)[a-z0-9.-]*$", re.IGNORECASE)


def _should_proxy_api() -> bool:
    if not _proxy_url:
        return False
    return _routing_mode in ("proxy_all", "split_api_proxy")


def _should_proxy_images() -> bool:
    if not _proxy_url:
        return False
    return _routing_mode in ("proxy_all", "split_img_proxy")


def _rewrite_image_url(url: str) -> str:
    """Rewrite a JM image/cover URL host to the preferred Image CDN when configured."""
    if not url or not _image_cdn or not _is_valid_public_domain(_image_cdn):
        return url
    try:
        from urllib.parse import urlsplit, urlunsplit
        parts = urlsplit(url)
        if parts.hostname and _IMAGE_CDN_HOST_RE.match(parts.hostname):
            netloc = _image_cdn if parts.port is None else f"{_image_cdn}:{parts.port}"
            return urlunsplit((parts.scheme, netloc, parts.path, parts.query, parts.fragment))
    except Exception:
        pass
    return url


def _get_doh_session():
    """Return a lazily-created persistent curl_cffi Session for DoH lookups."""
    global _doh_session
    if _doh_session is None:
        from curl_cffi import requests as cffi_requests
        _doh_session = cffi_requests.Session()
    return _doh_session


def _close_doh_session():
    global _doh_session
    if _doh_session is not None:
        try:
            _doh_session.close()
        except Exception:
            pass
        _doh_session = None


def _resolve_via_doh(hostname: str, doh_url: str = None, timeout: float = 3.5):
    """Resolve a public hostname to an IPv4 address using DoH (checks Kotlin-seeded cache first)."""
    import time
    host = (hostname or "").strip().lower()
    if not host or not _is_valid_public_domain(host):
        return None
    endpoint = (doh_url or _doh_url or "").strip()
    if not _DOH_URL_RE.match(endpoint):
        return None

    now = time.time()
    cache_key = (endpoint, host)
    with _doh_lock:
        cached = _doh_cache.get(cache_key)
        if cached and cached[1] > now:
            return cached[0]

    try:
        sess = _get_doh_session()
        resp = sess.get(
            endpoint,
            params={"name": host, "type": "A"},
            headers={"Accept": "application/dns-json"},
            timeout=timeout,
        )
        if resp.status_code == 200:
            data = resp.json()
            for ans in (data.get("Answer") or []):
                if isinstance(ans, dict) and ans.get("type") == 1:
                    ip_str = str(ans.get("data", "")).strip()
                    try:
                        ipaddress.ip_address(ip_str)
                        with _doh_lock:
                            _doh_cache[cache_key] = (ip_str, now + 300)
                        return ip_str
                    except ValueError:
                        continue
    except Exception:
        pass
    return None


def _build_curl_resolve_list(domains) -> list:
    """Build CURLOPT_RESOLVE entries ('host:443:ip') when DoH is enabled."""
    if not _doh_enabled or _should_proxy_api():
        return []
    entries = []
    seen = set()
    for d in domains or []:
        host = str(d or "").strip().lower()
        if not host or host in seen or not _is_valid_public_domain(host):
            continue
        seen.add(host)
        ip = _resolve_via_doh(host)
        if ip:
            entries.append(f"{host}:443:{ip}")
    return entries


def _apply_network_meta(meta: dict, use_proxy: bool, target_domains=None):
    """Apply HTTP/2 connection reuse, DoH CURLOPT_RESOLVE, and proxy settings onto postman meta_data."""
    if not isinstance(meta, dict):
        return
    proxies = {"http": _proxy_url, "https": _proxy_url} if (use_proxy and _proxy_url) else None
    if proxies:
        meta["proxies"] = proxies
    else:
        meta.pop("proxies", None)

    # Configure HTTP/2 + DoH CURLOPT_RESOLVE on curl_cffi postman
    try:
        from curl_cffi.const import CurlHttpVersion, CurlOpt
        curl_opts = dict(meta.get("curl_options") or {})
        if _http2_enabled:
            curl_opts[CurlOpt.HTTP_VERSION] = CurlHttpVersion.V2_0
        else:
            curl_opts[CurlOpt.HTTP_VERSION] = CurlHttpVersion.V1_1

        resolves = _build_curl_resolve_list(target_domains)
        if resolves:
            curl_opts[CurlOpt.RESOLVE] = resolves
        else:
            curl_opts.pop(CurlOpt.RESOLVE, None)

        meta["curl_options"] = curl_opts
    except Exception:
        pass


def _apply_proxy(option=None, client=None):
    """Apply user-configured routing/proxy, HTTP/2, and DoH settings on jmcomic option/client."""
    use_proxy = _should_proxy_api()
    target_domains = []
    if _best_domain:
        target_domains.append(_best_domain)
    if _image_cdn:
        target_domains.append(_image_cdn)

    if option is not None:
        try:
            meta = option.client.postman.meta_data
            _apply_network_meta(meta, use_proxy=use_proxy, target_domains=target_domains)
        except Exception:
            pass
    if client is not None:
        try:
            postman = getattr(client, "postman", None)
            if postman is not None and hasattr(postman, "meta_data"):
                _apply_network_meta(postman.meta_data, use_proxy=use_proxy, target_domains=target_domains)
            elif use_proxy and _proxy_url:
                client["proxies"] = {"http": _proxy_url, "https": _proxy_url}
        except Exception:
            pass


def _close_client_session(client):
    """Explicitly close underlying curl_cffi/HTTP session and wipe cookies."""
    if client is None:
        return
    try:
        postman = getattr(client, "postman", None)
        if postman is not None:
            meta = getattr(postman, "meta_data", None)
            if isinstance(meta, dict):
                meta.pop("cookies", None)
            sess = getattr(postman, "session", None)
            if sess is not None and hasattr(sess, "close"):
                sess.close()
    except Exception:
        pass


def _is_non_retryable_api_error(exc: Exception) -> bool:
    """Return True for logical/auth/4xx errors where rotating API domains would only waste quota."""
    msg = str(exc or "").lower()
    non_retry_tokens = (
        "400", "401", "403", "404", "not found", "unauthorized",
        "不存在", "未找到", "登入", "登录", "登錄", "密码", "密碼",
        "password", "invalid", "参数", "參數", "cookie",
    )
    return any(tok in msg for tok in non_retry_tokens)


def _call_api(api_func, *args, **kwargs):
    """Call a jmcomic API function with smart, cookie-preserving domain failover.

    - Never retries or drops sessions on 4xx / auth / not-found errors.
    - On network/timeout/5xx errors, rotates to the next healthy domain in
      ``_fallback_domains`` (falling back to default list only as last resort)
      while preserving live session cookies and ``_username``.
    """
    global _best_domain, _jm_client, _jm_option
    client = _ensure_client()
    try:
        return api_func(client, *args, **kwargs)
    except Exception as first_exc:
        if _is_non_retryable_api_error(first_exc):
            raise

        with _state_lock:
            saved_cookies = None
            try:
                saved_cookies = dict(client["cookies"])
            except Exception:
                saved_cookies = None

            current = _best_domain
            next_domain = None
            for cand in _fallback_domains:
                if cand and cand != current and _is_valid_public_domain(cand):
                    next_domain = cand
                    break

            _close_client_session(_jm_client)
            _best_domain = next_domain
            _jm_client = None
            _jm_option = None

            try:
                fresh = _ensure_client()
                if saved_cookies:
                    try:
                        fresh["cookies"] = saved_cookies
                    except Exception:
                        pass
                if _username:
                    try:
                        fresh._username = _username
                    except Exception:
                        pass
                return api_func(fresh, *args, **kwargs)
            except Exception:
                raise first_exc


def health_check() -> str:
    """Return runtime capability information without performing network I/O."""
    return json.dumps({
        "python": platform.python_version(),
        "jmcomicInstalled": importlib.util.find_spec("jmcomic") is not None,
    })


def test_curl_cffi() -> str:
    """Check that the packaged native extension loads on the device."""
    try:
        import curl_cffi

        return json.dumps({
            "success": True,
            "package": "curl_cffi",
            "version": getattr(curl_cffi, "__version__", "unknown"),
        })
    except Exception as exc:  # Return native loader failures to Kotlin verbatim.
        return json.dumps({"success": False, "error": repr(exc)})


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------

def _ensure_jmcomic():
    """Import jmcomic lazily and return the module (raises ImportError if absent)."""
    import jmcomic
    return jmcomic


def _ensure_client():
    """Ensure a jmcomic client exists, creating a default one if needed.

    This allows browsing (categories_filter, get_album_detail, search) without
    requiring the user to log in first.  The API client auto-fetches cookies
    via ``setting()`` so anonymous browsing works.  If a best domain was
    selected by ``test_domains``, it is applied to the fresh client so all
    subsequent requests go through the fastest domain.
    """
    global _jm_option, _jm_client
    if _jm_client is None:
        jmcomic = _ensure_jmcomic()
        _jm_option = jmcomic.JmOption.default()
        _apply_proxy(_jm_option, None)
        _jm_client = _jm_option.new_jm_client()
        _apply_best_domain(_jm_option, _jm_client)
        _apply_proxy(_jm_option, _jm_client)
    return _jm_client


def _apply_best_domain(option=None, client=None):
    """Force the best measured domain onto a jmcomic option/client (if present).

    - ``option.client.domain`` feeds every client created from that option,
    - ``client.domain_list`` is the live list the client rotates through.
    A custom single-domain list is never clobbered by jmcomic's official
    auto domain update (update_old_api_domain only replaces the default list).
    """
    if not _best_domain:
        return
    if option is not None:
        try:
            option.client.domain = [_best_domain]
        except Exception:
            pass
    if client is not None:
        try:
            client.domain_list = [_best_domain]
        except Exception:
            pass


def _get_cover_url(album_id) -> str:
    """Construct the cover image URL for an album (rewritten to preferred Image CDN if set)."""
    try:
        try:
            from jmcomic import JmcomicText
        except ImportError:
            from jmcomic.jm_toolkit import JmcomicText
        raw_url = JmcomicText.get_album_cover_url(str(album_id), size='_3x4')
        return _rewrite_image_url(raw_url)
    except Exception:
        return ""


def _serialize_content_item(aid, info) -> dict:
    """Convert a ``(album_id, info_dict)`` tuple from JmPageContent into a JSON-safe dict."""
    return {
        "id": str(aid),
        "title": info.get("name", "") if isinstance(info, dict) else "",
        "author": info.get("author", "") if isinstance(info, dict) else "",
        "cover_url": _get_cover_url(aid),
    }


# ---------------------------------------------------------------------------
# Login / logout / status
# ---------------------------------------------------------------------------

def login(payload: dict) -> str:
    """Authenticate against the JM server.

    Payload keys:
        username (str, required)
        password (str, required)

    On success returns ``{"ok": true, "username": "..."}``.
    On failure returns ``{"ok": false, "error": "..."}``.
    """
    global _jm_option, _jm_client, _username, _user_info

    username = (payload.get("username") or "").strip()
    password = payload.get("password") or ""

    if not username or not password:
        return json.dumps({"ok": False, "error": "用户名和密码不能为空"})

    try:
        jmcomic = _ensure_jmcomic()

        # Create a fresh option + client for each login attempt so stale
        # cookies from a previous session don't interfere.
        _jm_option = jmcomic.JmOption.default()
        _apply_proxy(_jm_option, None)
        _jm_client = _jm_option.new_jm_client()
        _apply_best_domain(_jm_option, _jm_client)
        _apply_proxy(_jm_option, _jm_client)

        # JmApiClient.login(username, password) -- POSTs to /login and stores
        # session cookies on the client.  Returns a JmApiResp containing
        # user profile data (uid, level, coin, album_favorites, etc.).
        resp = _jm_client.login(username, password)
        _jm_client._username = username
        _username = username
        _user_info = {"username": username}

        # Try to extract richer user info from the login response.
        try:
            resdata = getattr(resp, "resdata", None)
            if resdata is None:
                resdata = getattr(resp, "data", None)
            if isinstance(resdata, dict):
                _user_info.update(resdata)
                _user_info["username"] = username
        except Exception:
            pass

        # Export cookies so Kotlin can persist them for session restoration.
        # The client stores cookies as a plain dict in postman meta_data;
        # serialising it to JSON is trivial.
        try:
            session_cookies = dict(_jm_client['cookies'])
        except Exception:
            session_cookies = {}

        return json.dumps({
            "ok": True,
            "username": username,
            "user_info": _user_info,
            "cookies": session_cookies,
        })
    except Exception as exc:
        # Reset state on failure so we don't keep a half-initialised client.
        _jm_client = None
        _jm_option = None
        _username = None
        _user_info = {}
        return json.dumps({
            "ok": False,
            "error": str(exc),
        })


def restore_session(payload: dict) -> str:
    """Restore a saved session by injecting cookies into a fresh client.

    Creates a new ``JmOption`` + ``JmApiClient``, sets the saved cookies,
    and returns immediately without a verification network call.  This
    makes app startup instant — cookies are tested lazily when the app
    makes its first authenticated API request.  If that request fails,
    the caller can fall back to a full login at that point.

    Payload keys:
        cookies   (dict, required) -- saved cookie dict from login()
        username  (str, required)
        user_info (dict, optional) -- saved user info
    """
    global _jm_option, _jm_client, _username, _user_info

    cookies = payload.get("cookies")
    username = payload.get("username", "")
    user_info = payload.get("user_info", {})

    if not cookies or not username:
        return json.dumps({"ok": False, "error": "cookies 和 username 不能为空"})

    try:
        jmcomic = _ensure_jmcomic()

        # Create a fresh client and inject the saved cookies.
        _jm_option = jmcomic.JmOption.default()
        _apply_proxy(_jm_option, None)
        _jm_client = _jm_option.new_jm_client()
        _apply_best_domain(_jm_option, _jm_client)
        _apply_proxy(_jm_option, _jm_client)
        _jm_client['cookies'] = cookies
        _jm_client._username = username
        _username = username
        _user_info = user_info if isinstance(user_info, dict) else {}
        _user_info["username"] = username

        # No verification call — return success immediately.
        # Cookies will be tested naturally by the first API request.
        return json.dumps({
            "ok": True,
            "username": _username,
            "user_info": _user_info,
        })
    except Exception as exc:
        _jm_client = None
        _jm_option = None
        _username = None
        _user_info = {}
        return json.dumps({"ok": False, "error": str(exc)})


def logout(_payload: dict) -> str:
    """Discard the current client/session and wipe all live cookies and caches."""
    global _jm_option, _jm_client, _username, _user_info
    with _state_lock:
        _close_client_session(_jm_client)
        _close_doh_session()
        _jm_client = None
        _jm_option = None
        _username = None
        _user_info = {}
        _photo_cache.clear()
    return json.dumps({"ok": True})


def login_status(_payload: dict) -> str:
    """Return whether a client is active and the username if available."""
    if _jm_client is None or _username is None:
        return json.dumps({"loggedIn": False})
    return json.dumps({
        "loggedIn": True,
        "username": _username,
        "user_info": _user_info,
    })


def get_user_info(_payload: dict) -> str:
    """Return stored user info captured during login."""
    if not _user_info:
        return json.dumps({"ok": False, "error": "未登录"})
    return json.dumps({"ok": True, "user_info": _user_info})


# ---------------------------------------------------------------------------
# Browsing -- does NOT require login (uses _ensure_client)
# ---------------------------------------------------------------------------

_CATEGORY_TITLE_ALIASES = {
    "doujin": ("同人", "同人誌", "同人志"),
    "single": ("单本", "單本", "单行本", "單行本"),
    "short": ("短篇",),
    "hanman": ("韩漫", "韓漫"),
    "meiman": ("美漫", "欧美", "歐美"),
    "3d": ("3d",),
    "another_cosplay": ("cosplay", "角色扮演"),
    "doujin_cosplay": ("cosplay", "角色扮演"),
    "another": ("其他", "其他类", "其他類"),
}


def _item_matches_category(info: dict, category: str) -> bool:
    """Match an API item's category/category_sub against a primary category slug."""
    cat_key = (category or "").strip().lower()
    if not cat_key or cat_key in ("0", "all"):
        return True
    aliases = _CATEGORY_TITLE_ALIASES.get(cat_key)
    if not aliases:
        return True
    if not isinstance(info, dict):
        return False
    texts = []
    for field in ("category", "category_sub"):
        val = info.get(field)
        if isinstance(val, dict):
            t = str(val.get("title", "") or "").strip().lower()
            if t:
                texts.append(t)
        elif isinstance(val, str) and val.strip():
            texts.append(val.strip().lower())
    if not texts:
        return True
    return any(alias in txt for txt in texts for alias in aliases)


def categories_filter(payload: dict) -> str:
    """Fetch comics filtered by primary category, sub-category, date range, and sort order.

    JM mobile API `/categories/filter` contract:
    - `c`: primary category slug (or `{category}_{sub_category}` when sub_category is set)
    - `o`: `mr` (latest), `mv` (popularity all), `mv_t` (today), `mv_w` (week),
           `mv_m` (month), `tf` (most likes), `mp` (most pictures).
      Only `mv` accepts `_t/_w/_m` time suffixes; sending `mr_w` / `tf_t` is rejected
      or silently ignored by JM servers.
    """
    page = max(1, int(payload.get("page", 1)))
    time_range = str(payload.get("time", "a") or "a").strip().lower()
    category = str(payload.get("category", "0") or "0").strip()
    sub_category = str(payload.get("sub_category", "") or "").strip()
    order_by = str(payload.get("order_by", "mv") or "mv").strip().lower()

    if category == "doujin_cosplay":
        category = "another_cosplay"
    if order_by not in ("mr", "mv", "tf", "mp"):
        order_by = "mv"
    if time_range not in ("a", "t", "w", "m"):
        time_range = "a"

    # Build the exact `o` value JM mobile API understands
    if time_range != "a":
        # JM mobile API only supports time-scoped rankings with popularity (`mv_t`, `mv_w`, `mv_m`)
        effective_o = f"mv_{time_range}"
        effective_time = time_range
        effective_order = "mv"
    else:
        effective_o = order_by
        effective_time = "a"
        effective_order = order_by

    effective_c = category
    if sub_category and category and category != "0":
        effective_c = f"{category}_{sub_category}"

    try:
        def _run_filter(c):
            if hasattr(c, "req_api") and hasattr(c, "append_params_to_url"):
                from jmcomic.jm_toolkit import JmPageTool
                params = {
                    "page": page,
                    "order": "",
                    "c": effective_c,
                    "o": effective_o,
                }
                url = c.append_params_to_url(getattr(c, "API_CATEGORIES_FILTER", "/categories/filter"), params)
                resp = c.req_api(url)
                return JmPageTool.parse_api_to_search_page(resp.model_data, page)
            return c.categories_filter(
                page=page,
                time=effective_time,
                category=effective_c,
                order_by=effective_order,
            )

        result = _call_api(_run_filter)

        items = []
        for aid, info in result.content:
            items.append(_serialize_content_item(aid, info))

        return json.dumps({
            "ok": True,
            "items": items,
            "total": result.total,
            "page": page,
            "effective_order": effective_o,
            "effective_category": effective_c,
        })
    except Exception as exc:
        return json.dumps({
            "ok": False,
            "error": str(exc),
        })


def get_album_detail(payload: dict) -> str:
    """Fetch full detail for a single album.

    Payload keys:
        album_id (str/int, required)
    """
    album_id = str(payload.get("album_id", "")).strip()
    if not album_id:
        return json.dumps({"ok": False, "error": "album_id不能为空"})

    try:
        album = _call_api(lambda c: c.get_album_detail(album_id))

        episodes = []
        for ep in album.episode_list:
            # episode_list items are (photo_id, photo_index, photo_title)
            pid, pindex, pname = ep
            episodes.append({
                "id": str(pid),
                "index": str(pindex),
                "title": str(pname),
            })

        return json.dumps({
            "ok": True,
            "album": {
                "id": str(album.album_id),
                "title": album.name,
                "author": album.author,
                "description": album.description or "",
                "tags": list(album.tags) if album.tags else [],
                "page_count": album.page_count,
                "pub_date": getattr(album, "pub_date", ""),
                "update_date": getattr(album, "update_date", ""),
                "likes": str(getattr(album, "likes", "") or ""),
                "views": str(getattr(album, "views", "") or ""),
                "cover_url": _get_cover_url(album_id),
                "episodes": episodes,
            },
        })
    except Exception as exc:
        return json.dumps({
            "ok": False,
            "error": str(exc),
        })


def _serialize_comment(c):
    """Serialize a JmAlbumComment to a JSON-serializable dict."""
    likes = getattr(c, 'likes', None)
    return {
        "id": str(getattr(c, 'comment_id', '') or getattr(c, 'cid', '') or ""),
        "user_id": str(getattr(c, 'user_id', '') or ""),
        "username": getattr(c, 'nickname', None) or getattr(c, 'username', None) or "",
        "content": getattr(c, 'content', "") or "",
        "created_at": str(getattr(c, 'created_at', '') or getattr(c, 'time', '') or ""),
        "likes": likes if likes is not None else -1,
        "is_spoiler": bool(getattr(c, 'is_spoiler', False)),
        "replies": [_serialize_comment(r) for r in (getattr(c, 'replies', None) or [])],
    }


def get_album_comments(payload: dict) -> str:
    """Fetch comments for an album.

    Payload keys:
        album_id (str, required)
        page     (int, optional, default 1)
    """
    album_id = str(payload.get("album_id", "")).strip()
    if not album_id:
        return json.dumps({"ok": False, "error": "album_id不能为空"})

    page = int(payload.get("page", 1))

    try:
        comment_page = _call_api(
            lambda c: c.album_pagination(album_id, page=page)
        )

        comments = [_serialize_comment(c) for c in comment_page]

        return json.dumps({
            "ok": True,
            "total": getattr(comment_page, 'total', 0) or 0,
            "page": page,
            "page_count": getattr(comment_page, 'page_count', None) or 1,
            "comments": comments,
        })
    except Exception as exc:
        return json.dumps({
            "ok": False,
            "error": str(exc),
        })


_MULTI_SEARCH_CACHE = {}  # {cache_key: dict(expires, depth, has_more_up, inc_pages, exc_ids, inc_has_more, inc_main_tags, items)}
_MULTI_SEARCH_LOCK = threading.Lock()
_MULTI_SEARCH_PAGE_SIZE = 24
_MULTI_SEARCH_MAX_DEPTH = 12


def _is_cjk_tag_token(token: str) -> bool:
    """Return True if token contains CJK characters (typical Chinese/Japanese manga tags)."""
    return any("\u4e00" <= ch <= "\u9fff" or "\u3040" <= ch <= "\u30ff" for ch in token)


def _parse_multi_tag_query(raw_query: str, main_tag: int):
    """Parse search query into (include_tokens, exclude_tokens, use_multi_engine).

    Supports:
    - `纯爱 校园`, `纯爱+校园`, `+纯爱 +校园`, `纯爱, 全彩`, `纯爱、无修正`
    - Exclusions with `-`: `纯爱 巨乳 -NTR`, `+全彩 -重口`
    - Keeps JM album IDs (`123456`, `JM123456`) and normal ASCII title searches untouched.
    """
    q = (raw_query or "").strip()
    if not q or re.fullmatch(r"(?:jm)?\d{4,10}", q, re.IGNORECASE):
        return [q] if q else [], [], False

    has_explicit_syntax = bool(
        re.search(r"[+,\uFF0C\u3001;；]", q) or re.search(r"(?:^|\s)-[^\s-]+", q)
    )
    # Normalize commas/Chinese separators and spaced `+` into whitespace-separated tokens
    normalized = re.sub(r"[,\uFF0C\u3001;；]+", " ", q)
    # Split `A+B` into `A B`, while keeping leading `-tag` intact
    raw_parts = []
    for chunk in normalized.split():
        if chunk.startswith("-") and len(chunk) > 1:
            raw_parts.append(chunk)
        elif "+" in chunk:
            for sub in chunk.split("+"):
                sub = sub.strip()
                if sub:
                    raw_parts.append(sub)
        else:
            raw_parts.append(chunk)

    includes = []
    excludes = []
    seen_inc = set()
    seen_exc = set()
    for tok in raw_parts:
        if tok.startswith("-") and len(tok) > 1:
            clean = tok[1:].strip()
            if clean and clean.lower() not in seen_exc:
                seen_exc.add(clean.lower())
                excludes.append(clean)
        else:
            clean = tok.lstrip("+").strip()
            if clean and clean.lower() not in seen_inc:
                seen_inc.add(clean.lower())
                includes.append(clean)

    if not includes:
        return [q], [], False

    # Use accurate multi-tag intersection/exclusion engine when:
    # 1. Explicit exclusion (`-tag`) is present, OR
    # 2. 2+ include tokens AND (explicit tag mode main_tag==3, explicit `+`/`,` syntax,
    #    or space-separated short CJK/tag tokens like `纯爱 全彩` / `巨乳 3D`).
    use_multi = bool(excludes) or (
        len(includes) >= 2
        and (
            main_tag == 3
            or has_explicit_syntax
            or (
                any(_is_cjk_tag_token(t) for t in includes)
                and all(len(t) <= 10 for t in includes)
            )
        )
    )
    return includes, excludes, use_multi


def _exec_single_search(c, query_str, page_num, main_tag_val, order_by, time_range, category, year, month):
    """Execute one JM `/search` API call and return JmSearchPage."""
    if hasattr(c, "req_api") and hasattr(c, "append_params_to_url"):
        from jmcomic.jm_toolkit import JmPageTool
        from jmcomic.jm_entity import JmSearchPage
        params = {
            "main_tag": main_tag_val,
            "search_query": query_str,
            "page": page_num,
            "o": order_by,
            "t": time_range,
        }
        if year is not None and str(year).strip():
            params["y"] = str(year).strip()
        if month is not None and str(month).strip():
            params["m"] = str(month).strip()
        url = c.append_params_to_url(getattr(c, "API_SEARCH", "/search"), params)
        resp = c.req_api(url)
        data = resp.model_data
        if data.get("redirect_aid", None) is not None:
            aid = data.redirect_aid
            return JmSearchPage.wrap_single_album(c.get_album_detail(aid), page_num)
        return JmPageTool.parse_api_to_search_page(data, page_num)
    return c.search(
        search_query=query_str,
        page=page_num,
        main_tag=main_tag_val,
        order_by=order_by,
        time=time_range,
        category=category,
        sub_category=None,
    )


def _search_multi_tag(
    include_tokens,
    exclude_tokens,
    page,
    order_by,
    time_range,
    category,
    year,
    month,
    requested_main_tag,
):
    """Accurate multi-tag AND intersection + NOT exclusion search with 2D parallel fetching,
    incremental depth caching, and out-of-range page clamping.
    """
    import time
    from concurrent.futures import ThreadPoolExecutor

    now = time.time()
    cache_key = (
        tuple(t.lower() for t in include_tokens),
        tuple(t.lower() for t in exclude_tokens),
        order_by,
        time_range,
        category,
        str(year or ""),
        str(month or ""),
        int(requested_main_tag),
    )

    needed_count = page * _MULTI_SEARCH_PAGE_SIZE
    prev_state = None
    with _MULTI_SEARCH_LOCK:
        cached = _MULTI_SEARCH_CACHE.get(cache_key)
        if cached and cached["expires"] > now:
            prev_state = cached
            cached_items = cached["items"]
            cached_depth = cached["depth"]
            has_more_up = cached["has_more_up"]
            if len(cached_items) >= needed_count or not has_more_up or cached_depth >= _MULTI_SEARCH_MAX_DEPTH:
                max_page = max(1, (len(cached_items) + _MULTI_SEARCH_PAGE_SIZE - 1) // _MULTI_SEARCH_PAGE_SIZE)
                actual_page = min(page, max_page) if cached_items else page
                start = (actual_page - 1) * _MULTI_SEARCH_PAGE_SIZE
                slice_items = cached_items[start:start + _MULTI_SEARCH_PAGE_SIZE]
                resp = {
                    "ok": True,
                    "items": slice_items,
                    "raw_count": len(slice_items),
                    "total": len(cached_items),
                    "page": actual_page,
                    "max_page": max_page,
                    "single": False,
                    "multi_tag": True,
                }
                if cached_items and actual_page != page:
                    resp["clamped_page"] = actual_page
                return resp

    tag_main = 3 if requested_main_tag in (0, 3) else requested_main_tag
    # Scale upstream depth smoothly with requested page (up to 12 pages per tag),
    # and fetch ONLY the delta pages beyond any already-cached depth.
    target_depth = min(_MULTI_SEARCH_MAX_DEPTH, max(3, page + 2))

    if prev_state is not None:
        prev_depth = prev_state["depth"]
        inc_pages = [dict(p) for p in prev_state["inc_pages"]]
        inc_has_more = list(prev_state["inc_has_more"])
        inc_main_tags = list(prev_state["inc_main_tags"])
        exc_ids = set(prev_state["exc_ids"])
    else:
        prev_depth = 0
        inc_pages = [{} for _ in include_tokens]
        inc_has_more = [True for _ in include_tokens]
        inc_main_tags = [tag_main for _ in include_tokens]
        exc_ids = set()

    def fetch_one_page(token: str, pg: int, mt: int):
        try:
            res = _call_api(
                lambda c, q=token, p=pg, m=mt: _exec_single_search(
                    c, q, p, m, order_by, time_range, category, year, month
                )
            )
            return list(getattr(res, "content", []) or [])
        except Exception:
            return []

    pages_to_fetch = list(range(prev_depth + 1, target_depth + 1))
    if pages_to_fetch:
        tasks = []
        for idx, tok in enumerate(include_tokens):
            if not inc_has_more[idx]:
                continue
            for pg in pages_to_fetch:
                tasks.append(("inc", idx, tok, pg, inc_main_tags[idx]))
        if prev_depth == 0:
            for tok in exclude_tokens:
                for pg in (1, 2):
                    tasks.append(("exc", -1, tok, pg, 3))

        max_workers = min(8, max(1, len(tasks)))
        results = {}
        with ThreadPoolExecutor(max_workers=max_workers) as pool:
            fut_map = {
                pool.submit(fetch_one_page, tok, pg, mt): (kind, idx, tok, pg, mt)
                for (kind, idx, tok, pg, mt) in tasks
            }
            for fut, meta in fut_map.items():
                try:
                    results[meta] = fut.result()
                except Exception:
                    results[meta] = []

        # Fallback: if page 1 of an include token returned 0 in strict tag mode (3),
        # retry pages_to_fetch for that token in parallel using site mode (0).
        retry_tasks = []
        for idx, tok in enumerate(include_tokens):
            if prev_depth == 0 and inc_main_tags[idx] == 3:
                p1 = results.get(("inc", idx, tok, 1, 3), [])
                if not p1:
                    inc_main_tags[idx] = 0
                    for pg in pages_to_fetch:
                        retry_tasks.append(("inc", idx, tok, pg, 0))
        if retry_tasks:
            with ThreadPoolExecutor(max_workers=min(8, len(retry_tasks))) as pool:
                fut_map = {
                    pool.submit(fetch_one_page, tok, pg, mt): (kind, idx, tok, pg, mt)
                    for (kind, idx, tok, pg, mt) in retry_tasks
                }
                for fut, meta in fut_map.items():
                    try:
                        results[meta] = fut.result()
                    except Exception:
                        results[meta] = []

        for idx, tok in enumerate(include_tokens):
            if not inc_has_more[idx]:
                continue
            mt = inc_main_tags[idx]
            for pg in pages_to_fetch:
                entries = results.get(("inc", idx, tok, pg, mt), [])
                inc_pages[idx][pg] = entries
                if len(entries) < 20:
                    inc_has_more[idx] = False

        if prev_depth == 0:
            for tok in exclude_tokens:
                for pg in (1, 2):
                    for aid, _ in results.get(("exc", -1, tok, pg, 3), []):
                        exc_ids.add(str(aid))

    # Build ordered rank maps per include token from all fetched pages 1..target_depth
    inc_maps = []
    for idx in range(len(include_tokens)):
        ordered_map = {}
        rank = 0
        for pg in sorted(inc_pages[idx].keys()):
            for aid, info in inc_pages[idx][pg]:
                aid_str = str(aid)
                if aid_str not in ordered_map:
                    ordered_map[aid_str] = (rank, info)
                    rank += 1
        inc_maps.append(ordered_map)

    # Compute strict mathematical intersection across ALL include tags
    if not inc_maps:
        intersected_items = []
    else:
        common_ids = set(inc_maps[0].keys())
        for m in inc_maps[1:]:
            common_ids &= set(m.keys())
        common_ids -= exc_ids

        exc_lower = [e.lower() for e in exclude_tokens]
        scored = []
        for aid_str in common_ids:
            rank_sum = sum(m[aid_str][0] for m in inc_maps)
            info = inc_maps[0][aid_str][1]
            title_l = str(info.get("name", "") if isinstance(info, dict) else "").lower()
            if exc_lower and any(ex in title_l for ex in exc_lower):
                continue
            if not _item_matches_category(info, category):
                continue
            scored.append((rank_sum, aid_str, info))

        scored.sort(key=lambda x: x[0])
        intersected_items = [_serialize_content_item(aid_str, info) for _, aid_str, info in scored]

    new_depth = max(prev_depth, target_depth)
    has_more_up = all(inc_has_more) and new_depth < _MULTI_SEARCH_MAX_DEPTH
    with _MULTI_SEARCH_LOCK:
        if len(_MULTI_SEARCH_CACHE) >= 16:
            oldest_k = min(_MULTI_SEARCH_CACHE.items(), key=lambda kv: kv[1]["expires"])[0]
            _MULTI_SEARCH_CACHE.pop(oldest_k, None)
        _MULTI_SEARCH_CACHE[cache_key] = {
            "expires": now + 240.0,
            "depth": new_depth,
            "has_more_up": has_more_up,
            "inc_pages": inc_pages,
            "inc_has_more": inc_has_more,
            "inc_main_tags": inc_main_tags,
            "exc_ids": exc_ids,
            "items": intersected_items,
        }

    max_page = max(1, (len(intersected_items) + _MULTI_SEARCH_PAGE_SIZE - 1) // _MULTI_SEARCH_PAGE_SIZE)
    actual_page = min(page, max_page) if intersected_items else page
    start = (actual_page - 1) * _MULTI_SEARCH_PAGE_SIZE
    slice_items = intersected_items[start:start + _MULTI_SEARCH_PAGE_SIZE]
    resp = {
        "ok": True,
        "items": slice_items,
        "raw_count": len(slice_items),
        "total": len(intersected_items),
        "page": actual_page,
        "max_page": max_page,
        "single": False,
        "multi_tag": True,
    }
    if intersected_items and actual_page != page:
        resp["clamped_page"] = actual_page
    return resp


def search(payload: dict) -> str:
    """Search for comics by keyword/tag/author with accurate multi-tag AND/NOT filtering,
    sort, date (year/month), and primary-category filtering.
    """
    import datetime

    query = (payload.get("query") or "").strip()
    if not query:
        return json.dumps({"ok": False, "error": "搜索关键词不能为空"})

    page = max(1, int(payload.get("page", 1)))
    order_by = str(payload.get("order_by", "mr") or "mr").strip().lower()
    if order_by not in ("mr", "mv", "tf", "mp", "old"):
        order_by = "mr"
    time_range = str(payload.get("time", "a") or "a").strip().lower()
    category = str(payload.get("category", "0") or "0").strip()
    if category == "doujin_cosplay":
        category = "another_cosplay"
    main_tag = int(payload.get("main_tag", 0))

    year = payload.get("year")
    month = payload.get("month")
    # JM mobile API `/search` ignores legacy `t` param and expects `y` (year) & `m` (month)
    if (year is None or str(year).strip() == "") and time_range in ("t", "w", "m", "y"):
        now = datetime.datetime.now()
        year = now.year
        if time_range in ("t", "w", "m"):
            month = now.month

    include_tokens, exclude_tokens, use_multi = _parse_multi_tag_query(query, main_tag)

    try:
        if use_multi:
            res_dict = _search_multi_tag(
                include_tokens=include_tokens,
                exclude_tokens=exclude_tokens,
                page=page,
                order_by=order_by,
                time_range=time_range,
                category=category,
                year=year,
                month=month,
                requested_main_tag=main_tag,
            )
            return json.dumps(res_dict)

        single_query = include_tokens[0] if len(include_tokens) == 1 else query
        result = _call_api(
            lambda c: _exec_single_search(
                c, single_query, page, main_tag, order_by, time_range, category, year, month
            )
        )
        is_single = bool(getattr(result, "is_single_album", False))

        items = []
        raw_count = 0
        for aid, info in result.content:
            raw_count += 1
            if is_single or _item_matches_category(info, category):
                items.append(_serialize_content_item(aid, info))

        return json.dumps({
            "ok": True,
            "items": items,
            "raw_count": raw_count,
            "total": result.total,
            "page": page,
            "single": is_single,
        })
    except Exception as exc:
        return json.dumps({
            "ok": False,
            "error": str(exc),
        })


# ---------------------------------------------------------------------------
# Reader -- progressive image loading (no login required)
# ---------------------------------------------------------------------------

# Cache JmPhotoDetail objects and site-wide scramble_id so repeated chapter opens
# avoid a second slow HTML round-trip (/chapter_view_template) on every chapter.
_photo_cache = {}
_cached_scramble_id = None


def _get_photo(photo_id: str):
    """Get (cached) JmPhotoDetail, fetching scramble_id only once per session."""
    global _cached_scramble_id
    if photo_id not in _photo_cache:
        need_scramble = _cached_scramble_id is None
        photo = _call_api(
            lambda c: c.get_photo_detail(
                photo_id, fetch_album=False, fetch_scramble_id=need_scramble
            )
        )
        if need_scramble:
            try:
                sid = int(getattr(photo, "scramble_id", 0) or 0)
                if sid > 0:
                    _cached_scramble_id = sid
            except Exception:
                pass
        else:
            try:
                photo.scramble_id = _cached_scramble_id
            except Exception:
                pass
        _photo_cache[photo_id] = photo
    return _photo_cache[photo_id]


def _read_image_size(filepath):
    """Read image width/height from file header without PIL.

    Supports JPEG, PNG, and WebP — the three formats JM serves.
    Returns (width, height) or (None, None) if the format is unknown.
    """
    import struct

    with open(filepath, 'rb') as f:
        head = f.read(32)

    # PNG: 8-byte signature + IHDR chunk (width, height as big-endian uint32)
    if head[:8] == b'\x89PNG\r\n\x1a\n':
        w, h = struct.unpack('>II', head[16:24])
        return w, h

    # JPEG: parse SOF0/SOF1/SOF2 markers for dimensions
    if head[:3] == b'\xff\xd8\xff':
        with open(filepath, 'rb') as f:
            f.read(2)  # skip SOI marker
            while True:
                marker_bytes = f.read(2)
                if len(marker_bytes) < 2:
                    break
                m = struct.unpack('>H', marker_bytes)[0]
                # SOF markers: 0xFFC0-0xFFCF (excluding 0xFFC4, 0xFFC8, 0xFFCC)
                if m in (0xffc0, 0xffc1, 0xffc2, 0xffc3,
                         0xffc5, 0xffc6, 0xffc7,
                         0xffc9, 0xffca, 0xffcb,
                         0xffcd, 0xffce, 0xffcf):
                    f.read(3)  # skip length(2) + precision(1)
                    h, w = struct.unpack('>HH', f.read(4))
                    return w, h
                else:
                    length = struct.unpack('>H', f.read(2))[0]
                    f.read(length - 2)

    # WebP: RIFF container
    if head[:4] == b'RIFF' and head[8:12] == b'WEBP':
        chunk_type = head[12:16]
        if chunk_type == b'VP8 ':
            # VP8 lossy: width/height at offset 26-29 (little-endian uint16, 14 bits)
            w = struct.unpack('<H', head[26:28])[0] & 0x3fff
            h = struct.unpack('<H', head[28:30])[0] & 0x3fff
            return w, h
        elif chunk_type == b'VP8L':
            # VP8 lossless: dimensions packed in a uint32 at offset 21-24
            bits = struct.unpack('<I', head[21:25])[0]
            w = (bits & 0x3fff) + 1
            h = ((bits >> 14) & 0x3fff) + 1
            return w, h
        elif chunk_type == b'VP8X':
            # VP8 extended: width-1 at offset 24-26, height-1 at offset 27-29
            w = struct.unpack('<I', head[24:27] + b'\x00')[0] + 1
            h = struct.unpack('<I', head[27:30] + b'\x00')[0] + 1
            return w, h

    return None, None


def _calc_scramble_num(photo, photo_id: str, filename: str) -> int:
    """Calculate the strip count for descrambling a JM image.

    Uses ``JmImageTool.get_num`` with explicit parameters to avoid
    any ambiguity from ``get_num_by_detail`` attribute resolution.
    """
    try:
        from jmcomic import JmImageTool
    except ImportError:
        from jmcomic.jm_toolkit import JmImageTool

    filename_no_ext = filename.rsplit(".", 1)[0] if "." in filename else filename
    try:
        return int(JmImageTool.get_num(
            int(photo.scramble_id),
            int(photo_id),
            filename_no_ext,
        ))
    except Exception:
        return 0


def get_photo_info(payload: dict) -> str:
    """Return chapter metadata instantly (no image downloads).

    Also downloads the **first** raw image to read its dimensions, which
    are used as the default aspect ratio for all loading placeholders.
    Manga pages in the same chapter typically share the same ratio, so
    placeholder heights match final image heights — zero scroll jump.

    Payload keys:
        photo_id   (str, required)
        cache_dir  (str, required) -- used to check cache hits
    """
    photo_id = str(payload.get("photo_id", "")).strip()
    cache_dir = str(payload.get("cache_dir", "")).strip()
    if not photo_id or not cache_dir:
        return json.dumps({"ok": False, "error": "photo_id 和 cache_dir 不能为空"})

    try:
        photo = _get_photo(photo_id)

        raw_dir = _safe_join(cache_dir, "photos_raw", photo_id)
        decoded_dir = _safe_join(cache_dir, "photos_decoded", photo_id)

        images = []
        for i in range(len(photo.page_arr)):
            filename = _safe_path_component(photo.page_arr[i], "filename")
            num = _calc_scramble_num(photo, photo_id, filename)

            # Check if the descrambled (final) image already exists.
            decoded_path = _safe_join(decoded_dir, filename)
            cached = os.path.exists(decoded_path)

            # Expose direct HTTPS image URL so Kotlin can download pages asynchronously
            # via OkHttp HTTP/2 + DoH + CDN routing without contending on Python's GIL.
            img_url = ""
            try:
                img_detail = photo.create_image_detail(i)
                raw_img_url = getattr(img_detail, "img_url", "") or getattr(img_detail, "download_url", "") or ""
                img_url = _rewrite_image_url(str(raw_img_url))
            except Exception:
                img_url = ""

            images.append({
                "index": i,
                "filename": filename,
                "num": num,
                "cached": cached,
                "url": img_url,
            })

        # Read dimensions instantaneously if page 0 is already cached on disk;
        # do NOT block get_photo_info with a synchronous Python image download
        # so the reader opens immediately and Kotlin loads pages asynchronously.
        default_w, default_h = 0, 0
        if images:
            first_filename = images[0]["filename"]
            first_decoded_path = _safe_join(decoded_dir, first_filename)
            first_raw_path = _safe_join(raw_dir, first_filename)
            probe_path = first_decoded_path if os.path.exists(first_decoded_path) else first_raw_path
            if os.path.exists(probe_path):
                w, h = _read_image_size(probe_path)
                default_w, default_h = w or 0, h or 0

        return json.dumps({
            "ok": True,
            "photo_id": photo_id,
            "title": photo.name,
            "page_count": len(images),
            "images": images,
            "default_width": default_w,
            "default_height": default_h,
        })
    except Exception as exc:
        return json.dumps({
            "ok": False,
            "error": str(exc),
        })


def download_image(payload: dict) -> str:
    """Download a single raw image by index (decode_image=False, no PIL).

    Payload keys:
        photo_id   (str, required)
        cache_dir  (str, required)
        index      (int, required) -- 0-based page index
    """
    photo_id = str(payload.get("photo_id", "")).strip()
    cache_dir = str(payload.get("cache_dir", "")).strip()
    index = int(payload.get("index", -1))
    if not photo_id or not cache_dir or index < 0:
        return json.dumps({"ok": False, "error": "photo_id, cache_dir, index 不能为空"})

    try:
        photo = _get_photo(photo_id)

        if index >= len(photo.page_arr):
            return json.dumps({"ok": False, "error": f"index {index} out of range ({len(photo.page_arr)})"})

        filename = _safe_path_component(photo.page_arr[index], "filename")
        save_dir = _safe_join(cache_dir, "photos_raw", photo_id)
        os.makedirs(save_dir, exist_ok=True)
        save_path = _safe_join(save_dir, filename)

        # Download raw bytes only if not already cached.
        if not os.path.exists(save_path):
            img_detail = photo.create_image_detail(index)
            client = _ensure_client()
            client.download_by_image_detail(
                img_detail,
                save_path,
                decode_image=False,
            )

        num = _calc_scramble_num(photo, photo_id, filename)

        # Read image dimensions so Kotlin can use the exact aspect ratio.
        img_w, img_h = _read_image_size(save_path)

        return json.dumps({
            "ok": True,
            "path": save_path,
            "index": index,
            "filename": filename,
            "num": num,
            "width": img_w or 0,
            "height": img_h or 0,
        })
    except Exception as exc:
        return json.dumps({
            "ok": False,
            "error": str(exc),
        })


def download_images_batch(payload: dict) -> str:
    """Download multiple raw images concurrently by index.

    Uses ThreadPoolExecutor for concurrent downloads (max 8 workers),
    skipping already-cached raw images. Returns results for all requested
    indices, including per-image success/failure status.

    Payload keys:
        photo_id   (str, required)
        cache_dir  (str, required)
        indices    (list of int, required) -- 0-based page indices
    """
    photo_id = str(payload.get("photo_id", "")).strip()
    cache_dir = str(payload.get("cache_dir", "")).strip()
    indices = payload.get("indices", [])
    if not photo_id or not cache_dir or not indices:
        return json.dumps({"ok": False, "error": "photo_id, cache_dir, indices 不能为空"})

    try:
        from concurrent.futures import ThreadPoolExecutor

        photo = _get_photo(photo_id)
        raw_dir = _safe_join(cache_dir, "photos_raw", photo_id)
        os.makedirs(raw_dir, exist_ok=True)

        def download_one(index):
            try:
                if index >= len(photo.page_arr):
                    return {"ok": False, "index": index, "error": f"index {index} out of range"}

                filename = _safe_path_component(photo.page_arr[index], "filename")
                save_path = _safe_join(raw_dir, filename)

                if not os.path.exists(save_path):
                    img_detail = photo.create_image_detail(index)
                    client = _ensure_client()
                    client.download_by_image_detail(
                        img_detail,
                        save_path,
                        decode_image=False,
                    )

                num = _calc_scramble_num(photo, photo_id, filename)
                img_w, img_h = _read_image_size(save_path)

                return {
                    "ok": True,
                    "index": index,
                    "filename": filename,
                    "path": save_path,
                    "num": num,
                    "width": img_w or 0,
                    "height": img_h or 0,
                }
            except Exception as exc:
                return {"ok": False, "index": index, "error": str(exc)}

        with ThreadPoolExecutor(max_workers=8) as executor:
            results = list(executor.map(download_one, indices))

        return json.dumps({"ok": True, "images": results})
    except Exception as exc:
        return json.dumps({
            "ok": False,
            "error": str(exc),
        })

def download_chapter(payload: dict) -> str:
    """Download ALL images for a single chapter (photo) with decode_image=False.

    This is the download-service counterpart of ``download_images_batch``.
    It downloads every page in the chapter concurrently (ThreadPoolExecutor,
    8 workers) and saves raw (still-scrambled) images to ``output_dir``.
    The Kotlin side then calls ``ImageDescrambler`` to descramble each image.

    Using ``decode_image=False`` avoids PIL entirely — the same approach
    that fixed the reader's WebP decoding issue in Chaquopy.

    Payload keys:
        photo_id    (str, required) -- chapter ID
        output_dir  (str, required) -- directory to save raw images
    """
    photo_id = str(payload.get("photo_id", "")).strip()
    output_dir = str(payload.get("output_dir", "")).strip()

    if not photo_id or not output_dir:
        return json.dumps({"ok": False, "error": "photo_id 和 output_dir 不能为空"})

    try:
        from concurrent.futures import ThreadPoolExecutor

        photo = _get_photo(photo_id)
        os.makedirs(output_dir, exist_ok=True)

        def download_one(index):
            try:
                if index >= len(photo.page_arr):
                    return {"ok": False, "index": index, "error": f"index {index} out of range"}

                filename = _safe_path_component(photo.page_arr[index], "filename")
                save_path = _safe_join(output_dir, filename)

                if not os.path.exists(save_path):
                    img_detail = photo.create_image_detail(index)
                    client = _ensure_client()
                    client.download_by_image_detail(
                        img_detail,
                        save_path,
                        decode_image=False,
                    )

                num = _calc_scramble_num(photo, photo_id, filename)
                img_w, img_h = _read_image_size(save_path)

                return {
                    "ok": True,
                    "index": index,
                    "filename": filename,
                    "path": save_path,
                    "num": num,
                    "width": img_w or 0,
                    "height": img_h or 0,
                }
            except Exception as exc:
                return {"ok": False, "index": index, "error": str(exc)}

        indices = list(range(len(photo.page_arr)))
        with ThreadPoolExecutor(max_workers=8) as executor:
            results = list(executor.map(download_one, indices))

        return json.dumps({
            "ok": True,
            "photo_id": photo_id,
            "title": photo.name,
            "page_count": len(results),
            "images": results,
        })
    except Exception as exc:
        return json.dumps({
            "ok": False,
            "error": str(exc),
        })


def favorite_folder(payload: dict) -> str:
    """Fetch the user's favorite albums.

    Payload keys (all optional):
        page     (int, default 1)
        order_by (str, default "mr")
        folder_id (str, default "0")
    """
    if _jm_client is None or _username is None:
        return json.dumps({"ok": False, "error": "未登录，请先登录"})

    page = int(payload.get("page", 1))
    order_by = payload.get("order_by", "mr")
    folder_id = payload.get("folder_id", "0")

    try:
        result = _jm_client.favorite_folder(
            page=page,
            order_by=order_by,
            folder_id=folder_id,
        )

        items = []
        for aid, info in result.content:
            items.append(_serialize_content_item(aid, info))

        folders = []
        try:
            if hasattr(result, "iter_folder_id_name"):
                for fid, fname in result.iter_folder_id_name():
                    folders.append({"id": str(fid), "name": str(fname)})
            elif hasattr(result, "folder_list") and isinstance(result.folder_list, list):
                for f in result.folder_list:
                    if isinstance(f, dict):
                        folders.append({
                            "id": str(f.get("FID", f.get("id", ""))),
                            "name": str(f.get("name", "")),
                        })
        except Exception:
            folders = []

        return json.dumps({
            "ok": True,
            "items": items,
            "folders": folders,
            "total": result.total,
            "page": page,
        })
    except Exception as exc:
        return json.dumps({
            "ok": False,
            "error": str(exc),
        })


def _album_chapter_entry(photo):
    """Build {title, files: [{filename, num}]} for one chapter's descramble map.

    Pure computation — no network — so it can run in before_photo while the
    album is still downloading, letting the Kotlin side descramble each
    chapter's files as they land.
    """
    files = []
    try:
        photo_id = str(getattr(photo, "id", ""))
        for fn in photo.page_arr:
            fn = str(fn)
            files.append({"filename": fn, "num": _calc_scramble_num(photo, photo_id, fn)})
    except Exception:
        pass
    return {
        "title": str(getattr(photo, "name", "") or ""),
        "files": files,
    }


def _atomic_write_json(path, data):
    """Write JSON atomically via temp file + os.replace so Kotlin pollers never read partial writes."""
    if not path:
        return
    tmp_path = f"{path}.tmp"
    try:
        with open(tmp_path, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False)
        os.replace(tmp_path, path)
    except Exception:
        try:
            if os.path.exists(tmp_path):
                os.remove(tmp_path)
        except Exception:
            pass


def _merge_descramble_entry(path, key, entry):
    """Merge one chapter entry into the descramble sidecar (single-writer, under lock)."""
    if not path:
        return
    try:
        existing = {}
        try:
            with open(path, "r", encoding="utf-8") as f:
                existing = json.load(f)
        except Exception:
            existing = {}
        existing[key] = entry
        _atomic_write_json(path, existing)
    except Exception:
        pass


def _append_ready_descramble_file(path, photo_id, title, filename, num):
    """Append a single completed raw image to the descramble sidecar atomically."""
    if not path or not photo_id or not filename:
        return
    try:
        existing = {}
        try:
            with open(path, "r", encoding="utf-8") as f:
                existing = json.load(f)
        except Exception:
            existing = {}
        chap = existing.get(photo_id)
        if not isinstance(chap, dict):
            chap = {"title": title or "", "files": []}
            existing[photo_id] = chap
        files = chap.setdefault("files", [])
        if not any(isinstance(x, dict) and x.get("filename") == filename for x in files):
            files.append({"filename": filename, "num": int(num)})
        _atomic_write_json(path, existing)
    except Exception:
        pass


def download_album_api(payload: dict) -> str:
    """Download an entire album with jmcomic's official ``download_album`` API.

    A fresh ``JmOption`` is built per call so the shared module-level option is
    never polluted.  The downloader is a custom ``JmDownloader`` subclass that
    reuses the app's shared (logged-in) client and reports progress through
    thread-safe ``before_photo`` / ``after_image`` hooks into a machine-readable
    JSON sidecar file that the Kotlin side polls.

    Multithreading: jmcomic downloads chapters on ``threading.photo`` parallel
    workers and each chapter's images on ``threading.image`` workers (defaults
    2 and 10, overridable).  Images are saved RAW (scrambled, ``decode=False``
    — no PIL) as ``{output_dir}/{photo_id}/{filename}``; Kotlin descrambles
    them afterwards via ``ImageDescrambler``.

    After the download completes, a descramble map is written to
    ``descramble_file``: ``{photo_id: {title, files: [{filename, num, path}]}}``
    so Kotlin can descramble every file in place.

    Payload keys:
        album_id       (str, required)
        output_dir     (str, required) -- base directory (jmcomic adds {photo_id}/)
        progress_file  (str, optional) -- JSON progress sidecar, polled by Kotlin
        descramble_file(str, optional) -- JSON descramble map sidecar
        image_threads  (int, default 10) -- concurrent image downloads per chapter
        photo_threads  (int, default 2)  -- concurrent chapters
    """
    album_id = str(payload.get("album_id", "")).strip()
    output_dir = str(payload.get("output_dir", "")).strip()
    progress_file = str(payload.get("progress_file", "")).strip()
    descramble_file = str(payload.get("descramble_file", "")).strip()
    try:
        image_threads = max(1, int(payload.get("image_threads", 10)))
        photo_threads = max(1, int(payload.get("photo_threads", 2)))
    except (TypeError, ValueError):
        image_threads, photo_threads = 10, 2

    if not album_id or not output_dir:
        return json.dumps({"ok": False, "error": "album_id 和 output_dir 不能为空"})

    state = {
        "status": "downloading",
        "total_images": 0,
        "downloaded_images": 0,
        "total_chapters": 0,
        "current_chapter": 0,
        "chapter_title": "",
        "error": None,
    }
    state_lock = threading.Lock()

    def write_progress():
        _atomic_write_json(progress_file, state)

    try:
        import os
        import time

        jmcomic = _ensure_jmcomic()
        _ensure_client()

        from jmcomic.jm_downloader import JmDownloader
        from jmcomic.jm_option import DirRule
        from jmcomic.jm_task_context import jm_task_context

        # Fresh option for this download only — the shared option stays untouched.
        # NOTE: DirRule parses its DSL at construction (into parser_list); the
        # plain `dir_rule.rule = ...` / `dir_rule.base_dir = ...` assignments are
        # ineffective, so build a fresh DirRule instead.
        option = jmcomic.JmOption.default()
        option.dir_rule = DirRule("Bd_Pid", base_dir=output_dir)  # {output_dir}/{photo_id}/
        option.download.threading.image = image_threads
        option.download.threading.photo = photo_threads
        option.download.image.decode = False      # raw scrambled files; Kotlin descrambles
        option.download.cache = True              # skip already-downloaded files (resume)

        # Compute totals up-front so progress has a denominator immediately.
        album = _ensure_client().get_album_detail(album_id)
        state["total_images"] = album.page_count if hasattr(album, "page_count") else 0
        state["total_chapters"] = len(album.episode_list)
        write_progress()

        class _AlbumProgressDownloader(JmDownloader):
            """JmDownloader that reuses the shared client and reports progress."""

            def create_client(self):
                # Reuse the app's shared (logged-in) client so cookies apply.
                return _ensure_client()

            def before_photo(self, photo, **kwargs):
                super().before_photo(photo)
                with state_lock:
                    state["current_chapter"] += 1
                    state["chapter_title"] = str(getattr(photo, "name", "") or "")
                    write_progress()
                    # Write this chapter's descramble map entry immediately so
                    # Kotlin can start descrambling its files while the album
                    # is still downloading.
                    if descramble_file:
                        _merge_descramble_entry(
                            descramble_file,
                            str(getattr(photo, "id", "")),
                            _album_chapter_entry(photo),
                        )

            def after_image(self, image=None, img_save_path=None, **kwargs):
                super().after_image(image, img_save_path)
                with state_lock:
                    state["downloaded_images"] += 1
                    write_progress()

        with jm_task_context(
            download_type="album",
            jm_id=str(album_id),
            task_started_at=time.perf_counter(),
        ):
            dler = _AlbumProgressDownloader(option)
            dler.download_album(album_id)

        failed_images = len(dler.download_failed_image)
        failed_photos = len(dler.download_failed_photo)
        state["status"] = "done"
        write_progress()

        # Build the descramble map: {photo_id: {title, files: [{filename, num, path}]}}
        descramble_map = {}
        if os.path.isdir(output_dir):
            for dirname in sorted(os.listdir(output_dir)):
                chapter_dir = os.path.join(output_dir, dirname)
                if not os.path.isdir(chapter_dir):
                    continue
                photo = None
                try:
                    photo = _get_photo(dirname)
                except Exception:
                    photo = None
                files = []
                for fn in sorted(os.listdir(chapter_dir)):
                    fp = os.path.join(chapter_dir, fn)
                    if not os.path.isfile(fp):
                        continue
                    if not fn.lower().endswith((".jpg", ".jpeg", ".png", ".webp", ".gif", ".avif", ".bmp", ".heif", ".heic", ".jxl")):
                        continue
                    num = _calc_scramble_num(photo, dirname, fn) if photo is not None else 0
                    files.append({"filename": fn, "num": num})
                if files:
                    descramble_map[dirname] = {
                        "title": str(getattr(photo, "name", "") or "") if photo is not None else "",
                        "files": files,
                    }
        if descramble_file:
            _atomic_write_json(descramble_file, descramble_map)

        total_files = sum(len(entry["files"]) for entry in descramble_map.values())
        return json.dumps({
            "ok": True,
            "album_id": album_id,
            "output_dir": output_dir,
            "total_images": state["total_images"],
            "total_files": total_files,
            "chapter_dirs": sorted(descramble_map.keys()),
            "failed_images": failed_images,
            "failed_photos": failed_photos,
        })
    except Exception as exc:
        state["status"] = "error"
        state["error"] = str(exc)
        write_progress()
        return json.dumps({"ok": False, "error": str(exc)})


def download_chapters_api(payload: dict) -> str:
    """Download ONLY the user-selected chapter IDs (photo_ids) for an album.

    Uses the same jmcomic JmDownloader progress/descramble sidecar contract as
    ``download_album_api``, but downloads strictly the requested ``photo_ids``
    instead of the entire album.
    """
    album_id = str(payload.get("album_id", "")).strip()
    raw_photo_ids = payload.get("photo_ids") or []
    output_dir = str(payload.get("output_dir", "")).strip()
    progress_file = str(payload.get("progress_file", "")).strip()
    descramble_file = str(payload.get("descramble_file", "")).strip()
    try:
        image_threads = max(1, int(payload.get("image_threads", 10)))
        photo_threads = max(1, int(payload.get("photo_threads", 2)))
    except (TypeError, ValueError):
        image_threads, photo_threads = 10, 2

    photo_ids = []
    seen = set()
    for pid in raw_photo_ids:
        s = str(pid or "").strip()
        if s and s not in seen:
            seen.add(s)
            photo_ids.append(s)

    if not album_id or not output_dir or not photo_ids:
        return json.dumps({"ok": False, "error": "album_id、output_dir 和 photo_ids 不能为空"})

    state = {
        "status": "downloading",
        "total_images": 0,
        "downloaded_images": 0,
        "total_chapters": len(photo_ids),
        "current_chapter": 0,
        "chapter_title": "",
        "error": None,
    }
    state_lock = threading.Lock()

    def write_progress():
        _atomic_write_json(progress_file, state)

    try:
        import time
        from concurrent.futures import ThreadPoolExecutor

        jmcomic = _ensure_jmcomic()
        _ensure_client()

        from jmcomic.jm_downloader import JmDownloader
        from jmcomic.jm_option import DirRule

        option = jmcomic.JmOption.default()
        option.dir_rule = DirRule("Bd_Pid", base_dir=output_dir)
        option.download.threading.image = image_threads
        option.download.threading.photo = photo_threads
        option.download.image.decode = False
        option.download.cache = True
        _apply_proxy(option, None)
        _apply_best_domain(option, None)

        # Honor split routing for chapter image downloads
        def _create_image_download_client():
            c = _ensure_client()
            if _routing_mode in ("split_api_proxy", "split_img_proxy"):
                try:
                    dl_opt = jmcomic.JmOption.default()
                    _apply_best_domain(dl_opt, None)
                    _apply_network_meta(
                        dl_opt.client.postman.meta_data,
                        use_proxy=_should_proxy_images(),
                        target_domains=[d for d in (_best_domain, _image_cdn) if d],
                    )
                    dl_client = dl_opt.new_jm_client()
                    _apply_best_domain(dl_opt, dl_client)
                    try:
                        dl_client["cookies"] = dict(c["cookies"])
                    except Exception:
                        pass
                    return dl_client
                except Exception:
                    pass
            return c

        # Pre-fetch selected chapter metadata to compute accurate total image denominator
        selected_photos = []
        counted_photo_ids = set()
        total_img_count = 0
        for pid in photo_ids:
            try:
                p = _get_photo(pid)
                selected_photos.append((pid, p))
                page_count = len(getattr(p, "page_arr", []) or [])
                if page_count > 0:
                    counted_photo_ids.add(str(pid))
                    total_img_count += page_count
            except Exception:
                selected_photos.append((pid, None))

        state["total_images"] = total_img_count
        state["total_chapters"] = len(photo_ids)
        write_progress()

        scramble_lookup = {}   # (photo_id, filename) -> (title, num)
        completed_img_keys = set()

        class _SelectedChaptersDownloader(JmDownloader):
            def create_client(self):
                return _create_image_download_client()

            def before_photo(self, photo, **kwargs):
                super().before_photo(photo)
                pid_str = str(getattr(photo, "id", "") or "")
                chap_title = str(getattr(photo, "name", "") or "")
                entry = _album_chapter_entry(photo)
                with state_lock:
                    if pid_str and pid_str not in counted_photo_ids:
                        counted_photo_ids.add(pid_str)
                        state["total_images"] += len(entry.get("files") or [])
                    for f_item in entry.get("files") or []:
                        fn = f_item.get("filename", "")
                        if pid_str and fn:
                            scramble_lookup[(pid_str, fn)] = (chap_title, int(f_item.get("num", 0)))
                    state["current_chapter"] = min(
                        state["current_chapter"] + 1,
                        max(state["total_chapters"], 1),
                    )
                    state["chapter_title"] = chap_title
                    write_progress()

            def after_image(self, image=None, img_save_path=None, **kwargs):
                super().after_image(image, img_save_path)
                norm_path = os.path.abspath(str(img_save_path)) if img_save_path else ""
                img_key = norm_path or f"{getattr(image, 'aid', '')}/{getattr(image, 'filename', '')}"
                with state_lock:
                    if img_key not in completed_img_keys:
                        completed_img_keys.add(img_key)
                        state["downloaded_images"] += 1
                        if state["downloaded_images"] > state["total_images"]:
                            state["total_images"] = state["downloaded_images"]
                        write_progress()
                    if descramble_file and norm_path:
                        fn = os.path.basename(norm_path)
                        pid_dir = os.path.basename(os.path.dirname(norm_path))
                        chap_title, num = scramble_lookup.get((pid_dir, fn), ("", 0))
                        _append_ready_descramble_file(descramble_file, pid_dir, chap_title, fn, num)

        dler = _SelectedChaptersDownloader(option)

        def download_one_photo(pid: str):
            dler.download_photo(pid)

        if photo_threads > 1 and len(photo_ids) > 1:
            with ThreadPoolExecutor(max_workers=min(photo_threads, len(photo_ids))) as pool:
                list(pool.map(download_one_photo, photo_ids))
        else:
            for pid in photo_ids:
                download_one_photo(pid)

        failed_images = len(getattr(dler, "download_failed_image", []))
        failed_photos = len(getattr(dler, "download_failed_photo", []))
        state["status"] = "done"
        write_progress()

        # Build descramble map ONLY for the requested chapter directories
        descramble_map = {}
        for pid in photo_ids:
            chapter_dir = _safe_join(output_dir, pid)
            if not os.path.isdir(chapter_dir):
                continue
            photo = None
            try:
                photo = _get_photo(pid)
            except Exception:
                photo = None
            files = []
            for fn in sorted(os.listdir(chapter_dir)):
                fp = os.path.join(chapter_dir, fn)
                if not os.path.isfile(fp):
                    continue
                if not fn.lower().endswith((".jpg", ".jpeg", ".png", ".webp", ".gif", ".avif", ".bmp", ".heif", ".heic", ".jxl")):
                    continue
                num = _calc_scramble_num(photo, pid, fn) if photo is not None else 0
                files.append({"filename": fn, "num": num})
            if files:
                descramble_map[pid] = {
                    "title": str(getattr(photo, "name", "") or "") if photo is not None else "",
                    "files": files,
                }

        if descramble_file:
            _atomic_write_json(descramble_file, descramble_map)

        total_files = sum(len(entry["files"]) for entry in descramble_map.values())
        return json.dumps({
            "ok": True,
            "album_id": album_id,
            "output_dir": output_dir,
            "total_images": state["total_images"],
            "total_files": total_files,
            "chapter_dirs": sorted(descramble_map.keys()),
            "failed_images": failed_images,
            "failed_photos": failed_photos,
        })
    except Exception as exc:
        state["status"] = "error"
        state["error"] = str(exc)
        write_progress()
        return json.dumps({"ok": False, "error": str(exc)})


# ---------------------------------------------------------------------------
# Domain speed test
# ---------------------------------------------------------------------------

def _probe_tcp(domain: str, timeout: float, target_ip: str = None):
    """One TCP-443 connect probe (optionally against a DoH-resolved IP). Returns (ok, latency_ms)."""
    import socket
    import time
    host = target_ip or domain
    start = time.perf_counter()
    try:
        sock = socket.create_connection((host, 443), timeout=timeout)
        sock.close()
        return True, (time.perf_counter() - start) * 1000
    except Exception:
        return False, 0.0


def test_domains(payload: dict) -> str:
    """Probe candidate domains (TCP 443, DoH-aware) for latency, returning min/avg/max & success rate."""
    raw_domains = payload.get("domains") or []
    if not isinstance(raw_domains, list) or not raw_domains:
        return json.dumps({"ok": False, "error": "domains 不能为空"})
    domains = [d.strip() for d in raw_domains if _is_valid_public_domain(d)]
    if not domains:
        return json.dumps({"ok": False, "error": "没有合法的域名"})
    try:
        probes = max(1, int(payload.get("probes", 3)))
        timeout = max(0.5, float(payload.get("timeout", 3.0)))
    except (TypeError, ValueError):
        probes, timeout = 3, 3.0
    apply_best = bool(payload.get("apply_best", True))

    from concurrent.futures import ThreadPoolExecutor

    def probe_one(domain):
        resolved_ip = ""
        via_doh = False
        if _doh_enabled:
            ip = _resolve_via_doh(domain)
            if ip:
                resolved_ip = ip
                via_doh = True
        lats = []
        for _ in range(probes):
            ok, ms = _probe_tcp(domain, timeout, target_ip=resolved_ip or None)
            if ok:
                lats.append(ms)
        return {
            "domain": domain,
            "resolved_ip": resolved_ip,
            "via_doh": via_doh,
            "min_ms": round(min(lats), 1) if lats else None,
            "avg_latency_ms": round(sum(lats) / len(lats), 1) if lats else None,
            "max_ms": round(max(lats), 1) if lats else None,
            "success_count": len(lats),
            "total_probes": probes,
            "http2": _http2_enabled,
            "success": len(lats) > 0,
        }

    with ThreadPoolExecutor(max_workers=min(6, len(domains))) as executor:
        results = list(executor.map(probe_one, domains))

    results.sort(key=lambda r: (
        not r["success"],
        r["avg_latency_ms"] if r["avg_latency_ms"] is not None else float("inf"),
    ))

    best = results[0] if results and results[0]["success"] else None
    if apply_best and best is not None:
        global _best_domain
        _best_domain = best["domain"]
        _apply_best_domain(_jm_option, _jm_client)

    return json.dumps({
        "ok": True,
        "best": best,
        "results": results,
        "applied": _best_domain,
    })


def configure_network(payload: dict) -> str:
    """Apply full network routing configuration (with Kotlin-seeded DoH IPs & healthy fallbacks).

    Preserves the warm client session when effective transport settings haven't changed.
    """
    import time
    global _routing_mode, _proxy_url, _best_domain, _image_cdn
    global _doh_enabled, _doh_url, _http2_enabled, _jm_client, _jm_option, _fallback_domains

    routing_mode = str(payload.get("routing_mode", _routing_mode) or "auto").strip().lower()
    if routing_mode not in ("auto", "direct", "proxy_all", "split_api_proxy", "split_img_proxy", "manual"):
        routing_mode = "auto"

    raw_proxy = str(payload.get("proxy", "") or "").strip()
    if raw_proxy and not _PROXY_RE.match(raw_proxy):
        return json.dumps({
            "ok": False,
            "error": "代理格式无效，请使用 http://、https:// 或 socks5:// 开头",
        })

    api_domain = str(payload.get("api_domain", "") or "").strip()
    if api_domain and not _is_valid_public_domain(api_domain):
        return json.dumps({"ok": False, "error": "API 域名格式不合法"})

    image_cdn = str(payload.get("image_cdn", "") or "").strip()
    if image_cdn and not _is_valid_public_domain(image_cdn):
        return json.dumps({"ok": False, "error": "图片 CDN 域名格式不合法"})

    doh_enabled = bool(payload.get("doh_enabled", _doh_enabled))
    doh_url = str(payload.get("doh_url", _doh_url) or "").strip()
    if doh_enabled and not _DOH_URL_RE.match(doh_url):
        return json.dumps({"ok": False, "error": "DoH 地址必须以 https:// 开头"})

    http2_enabled = bool(payload.get("http2_enabled", _http2_enabled))

    raw_fallbacks = payload.get("fallback_domains")
    clean_fallbacks = None
    if isinstance(raw_fallbacks, list):
        clean_fallbacks = [
            str(d).strip() for d in raw_fallbacks
            if isinstance(d, str) and _is_valid_public_domain(d.strip())
        ]

    raw_doh_hosts = payload.get("doh_hosts")
    seeded_hosts = {}
    if isinstance(raw_doh_hosts, dict):
        for h, ip in raw_doh_hosts.items():
            host_str = str(h or "").strip().lower()
            ip_str = str(ip or "").strip()
            if _is_valid_public_domain(host_str):
                try:
                    ipaddress.ip_address(ip_str)
                    seeded_hosts[host_str] = ip_str
                except ValueError:
                    pass

    with _state_lock:
        new_proxy = raw_proxy or None
        new_domain = api_domain if api_domain else (None if "api_domain" in payload else _best_domain)
        new_cdn = image_cdn or None
        new_doh_url = doh_url if doh_url else _doh_url

        transport_changed = (
            routing_mode != _routing_mode
            or new_proxy != _proxy_url
            or new_domain != _best_domain
            or doh_enabled != _doh_enabled
            or new_doh_url != _doh_url
            or http2_enabled != _http2_enabled
        )

        _routing_mode = routing_mode
        _proxy_url = new_proxy
        _best_domain = new_domain
        _image_cdn = new_cdn
        _doh_enabled = doh_enabled
        _doh_url = new_doh_url
        _http2_enabled = http2_enabled
        if clean_fallbacks is not None:
            _fallback_domains = clean_fallbacks

        now = time.time()
        with _doh_lock:
            if transport_changed:
                _doh_cache.clear()
                _close_doh_session()
            for h, ip_str in seeded_hosts.items():
                _doh_cache[(_doh_url, h)] = (ip_str, now + 600)

        # 仅在底层传输参数实际变化时才重建客户端，避免无谓关闭热连接
        if transport_changed and _jm_client is not None:
            saved_cookies = None
            try:
                saved_cookies = dict(_jm_client["cookies"])
            except Exception:
                saved_cookies = None
            _close_client_session(_jm_client)
            _jm_client = None
            _jm_option = None
            if saved_cookies is not None:
                try:
                    client = _ensure_client()
                    client["cookies"] = saved_cookies
                    if _username:
                        client._username = _username
                except Exception:
                    pass

    return json.dumps({
        "ok": True,
        "routing_mode": _routing_mode,
        "proxy": _proxy_url or "",
        "api_domain": _best_domain or "",
        "image_cdn": _image_cdn or "",
        "doh_enabled": _doh_enabled,
        "doh_url": _doh_url,
        "http2_enabled": _http2_enabled,
        "rebuilt": transport_changed,
    })


def set_domain(payload: dict) -> str:
    """Force the API client to use a specific domain (from the settings page).

    Payload keys:
        domain (str, required) -- e.g. "www.cdnutc.me"
    """
    domain = str(payload.get("domain", "")).strip()
    if not _is_valid_public_domain(domain):
        return json.dumps({"ok": False, "error": "domain 格式不合法"})

    global _best_domain
    _best_domain = domain
    _apply_best_domain(_jm_option, _jm_client)
    return json.dumps({"ok": True, "applied": _best_domain})


def set_proxy(payload: dict) -> str:
    """Configure an optional HTTP/HTTPS/SOCKS5 proxy for jmcomic network requests.

    Pass an empty string to disable the proxy.
    """
    global _proxy_url, _jm_client, _jm_option
    raw = str(payload.get("proxy", "") or "").strip()
    if raw and not _PROXY_RE.match(raw):
        return json.dumps({
            "ok": False,
            "error": "代理格式无效，请使用 http://、https:// 或 socks5:// 开头",
        })

    _proxy_url = raw or None
    saved_cookies = None
    if _jm_client is not None:
        try:
            saved_cookies = dict(_jm_client["cookies"])
        except Exception:
            saved_cookies = None

    _jm_client = None
    _jm_option = None
    if saved_cookies is not None:
        try:
            client = _ensure_client()
            client["cookies"] = saved_cookies
            if _username:
                client._username = _username
        except Exception:
            pass
    return json.dumps({"ok": True, "proxy": _proxy_url or ""})


def week_must_watch(payload: dict) -> str:
    """Fetch 'Must-Watch of the Week' (每周必看) comics.

    Uses JM's /week and /week/filter endpoints when available, with a seamless
    fallback to weekly most-viewed comics so the section always populates.
    """
    week_id = str(payload.get("week_id", "") or "").strip()
    week_type = str(payload.get("week_type", "") or "").strip()
    try:
        items = []
        week_title = "每周必看"
        try:
            client = _ensure_client()
            if hasattr(client, "req_api"):
                if not week_id or not week_type:
                    meta_resp = client.req_api("/week")
                    meta_data = getattr(meta_resp, "model_data", None) or getattr(meta_resp, "resdata", None)
                    if isinstance(meta_data, dict):
                        cats = meta_data.get("categories") or []
                        types = meta_data.get("type") or []
                        if not week_id and cats and isinstance(cats[0], dict):
                            week_id = str(cats[0].get("id", ""))
                            week_title = str(cats[0].get("time", "") or "每周必看")
                        if not week_type and types and isinstance(types[0], dict):
                            week_type = str(types[0].get("id", "manga"))
                if week_id:
                    filter_resp = client.req_api(
                        "/week/filter",
                        params={"id": week_id, "type": week_type or "manga"},
                    )
                    fdata = getattr(filter_resp, "model_data", None) or getattr(filter_resp, "resdata", None)
                    raw_list = fdata.get("list") if isinstance(fdata, dict) else None
                    if isinstance(raw_list, list):
                        for entry in raw_list:
                            if not isinstance(entry, dict):
                                continue
                            aid = str(entry.get("id", "")).strip()
                            if not aid:
                                continue
                            items.append({
                                "id": aid,
                                "title": str(entry.get("name", "") or ""),
                                "author": str(entry.get("author", "") or ""),
                                "cover_url": _get_cover_url(aid),
                            })
        except Exception:
            items = []

        if not items:
            result = _call_api(lambda c: c.categories_filter(
                page=1,
                time="w",
                category="0",
                order_by="mv",
            ))
            for aid, info in result.content:
                items.append(_serialize_content_item(aid, info))

        return json.dumps({
            "ok": True,
            "title": week_title,
            "items": items[:24],
        })
    except Exception as exc:
        return json.dumps({"ok": False, "error": str(exc)})


def random_comics(payload: dict) -> str:
    """Fetch a shuffled batch of random comics for discovery."""
    import random
    count = max(1, min(20, int(payload.get("count", 10))))
    try:
        order_by = random.choice(["mv", "tf", "mr"])
        page = random.randint(1, 35)
        result = _call_api(lambda c: c.categories_filter(
            page=page,
            time="a",
            category="0",
            order_by=order_by,
        ))
        items = [_serialize_content_item(aid, info) for aid, info in result.content]
        if not items:
            result = _call_api(lambda c: c.categories_filter(
                page=1,
                time="w",
                category="0",
                order_by="mv",
            ))
            items = [_serialize_content_item(aid, info) for aid, info in result.content]
        random.shuffle(items)
        return json.dumps({
            "ok": True,
            "items": items[:count],
        })
    except Exception as exc:
        return json.dumps({"ok": False, "error": str(exc)})


def toggle_favorite(payload: dict) -> str:
    """收藏 / 取消收藏（切换语义）。

    直接用 ``req_api`` 发 GET /favorite?aid={album_id}（``params`` 走查询字符串）。
    不使用库内置 ``add_favorite_album``，因为后者用 ``data=`` 传参，curl_cffi
    会把 ``data`` 放进 GET 请求体（POSTFIELDS），JM 服务器不处理 GET body，
    导致 ``aid`` 丢失、服务器返回收藏列表而非切换收藏——静默失败。

    Payload keys:
        album_id (str, required) -- 禁漫车号
    """
    album_id = str(payload.get("album_id", "")).strip()
    if not album_id:
        return json.dumps({"ok": False, "error": "album_id 不能为空"})

    if _username is None:
        return json.dumps({"ok": False, "error": "请先登入"})

    try:
        client = _ensure_client()

        # 确保 client._username 已设置（login / restore_session 可能遗漏）
        if getattr(client, '_username', None) is None:
            client._username = _username

        errors = []

        # 方式1: req_api GET /favorite?aid={album_id}（params 发查询字符串，服务器正确处理）
        if hasattr(client, 'req_api'):
            try:
                resp = client.req_api('/favorite', params={'aid': album_id})
                if hasattr(client, 'require_resp_status_ok'):
                    client.require_resp_status_ok(resp)
                return json.dumps({"ok": True})
            except Exception as exc1:
                err1 = str(exc1)
                errors.append(f"req_api GET params: {err1}")
                if any(kw in err1 for kw in ["登入", "登錄", "登录", "login", "401", "cookie", "unauthorized"]):
                    return json.dumps({"ok": False, "error": err1})

        # 方式2: req_api POST /favorite（data 放 body，POST 语义正确）
        if hasattr(client, 'req_api'):
            try:
                resp = client.req_api('/favorite', get=False, data={'aid': album_id})
                if hasattr(client, 'require_resp_status_ok'):
                    client.require_resp_status_ok(resp)
                return json.dumps({"ok": True})
            except Exception as exc2:
                err2 = str(exc2)
                errors.append(f"req_api POST: {err2}")
                if any(kw in err2 for kw in ["登入", "登錄", "登录", "login", "401", "cookie", "unauthorized"]):
                    return json.dumps({"ok": False, "error": err2})

        # 方式3: HTML 端点 POST /ajax/favorite_album
        try:
            resp = client.post(
                '/ajax/favorite_album',
                data={
                    'album_id': album_id,
                    'fid': '0',
                },
            )
            try:
                res = resp.json()
            except Exception:
                res = None

            if isinstance(res, dict) and res.get('status') == 1:
                return json.dumps({"ok": True})
            elif isinstance(res, dict):
                msg = res.get('msg', '')
                # "此圖片已經在您最喜愛的清單！" 視为成功
                if '已經在' in msg or '已经在' in msg or '最喜愛' in msg:
                    return json.dumps({"ok": True, "already": True})
                errors.append(f"html endpoint: {msg or resp.status_code}")
            else:
                errors.append(f"html endpoint: status={resp.status_code}")
        except Exception as exc3:
            errors.append(f"html endpoint: {exc3}")

        return json.dumps({"ok": False, "error": " | ".join(errors)})
    except Exception as exc:
        return json.dumps({"ok": False, "error": str(exc)})


# ---------------------------------------------------------------------------
# Dispatch table -- extend this to add new operations.
# ---------------------------------------------------------------------------
_OPERATIONS = {
    "health": lambda p: health_check(),
    "test_curl_cffi": lambda p: test_curl_cffi(),
    "login": login,
    "restore_session": restore_session,
    "logout": logout,
    "login_status": login_status,
    "get_user_info": get_user_info,
    "categories_filter": categories_filter,
    "get_album_detail": get_album_detail,
    "get_album_comments": get_album_comments,
    "get_photo_info": get_photo_info,
    "download_image": download_image,
    "download_images_batch": download_images_batch,
    "download_chapter": download_chapter,
    "download_album_api": download_album_api,
    "download_chapters_api": download_chapters_api,
    "test_domains": test_domains,
    "set_domain": set_domain,
    "set_proxy": set_proxy,
    "configure_network": configure_network,
    "week_must_watch": week_must_watch,
    "random_comics": random_comics,
    "toggle_favorite": toggle_favorite,
    "search": search,
    "favorite_folder": favorite_folder,
}


def invoke(operation: str, payload_json: str = "{}") -> str:
    """Dispatch approved operations and always return JSON.

    Add authorized functions through a small allow-list: never use UI input to
    execute arbitrary Python or dynamically resolve arbitrary call targets.
    """
    try:
        payload = json.loads(payload_json)
        if not isinstance(payload, dict):
            raise ValueError("payload must be a JSON object")

        handler = _OPERATIONS.get(operation)
        if handler is None:
            return json.dumps({
                "ok": False,
                "error": "unsupported_operation",
                "message": f"Operation '{operation}' is not configured.",
            })
        return handler(payload)

    except (TypeError, ValueError, json.JSONDecodeError) as exc:
        return json.dumps({"ok": False, "error": "invalid_request", "message": str(exc)})
    except Exception as exc:
        return json.dumps({
            "ok": False,
            "error": "unexpected",
            "message": str(exc),
        })
