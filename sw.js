/* 모멘트타이머 서비스워커 (v0.29) — 가벼운 오프라인 캐시
 *
 * 전략
 * - 페이지 이동(HTML): 네트워크 우선. 온라인이면 항상 최신 index.html을 받고,
 *   받은 응답을 캐시에 복사해 둔다. 오프라인이면 마지막으로 받은 index.html로 연다.
 * - 같은 출처의 정적 자산(매니페스트·아이콘·미리보기 이미지): 캐시 먼저 → 없으면 네트워크에서
 *   받아 캐시. 두 번째 방문부터는 오프라인에서도 앱이 그대로 열린다.
 * - 새 버전 알림(v0.27): 새 워커는 스스로 건너뛰지 않고 대기한다. 페이지의
 *   '새 버전 · 새로고침' 알약이 SKIP_WAITING 메시지를 보내면 그때 활성화한다.
 * - 그 밖의 요청은 가로채지 않는다: 다른 출처(방문자 수 API · Supabase JS CDN · Supabase API)와
 *   GET 이 아닌 요청은 브라우저가 평소처럼 처리한다. ?preview=1 같은 쿼리도 그대로 전달한다.
 */
const VERSION = 'v0.29';
const CACHE_NAME = 'moment-timer-' + VERSION;
const INDEX_URL = new URL('./index.html', self.registration.scope).href;
const STATIC_PATHS = [
  './manifest.webmanifest',
  './icon-192.png',
  './icon-512.png',
  './apple-touch-icon.png',
  './og-image.png',
  './privacy.html',
];

self.addEventListener('install', (event) => {
  event.waitUntil((async () => {
    const cache = await caches.open(CACHE_NAME);
    const urls = [INDEX_URL].concat(STATIC_PATHS.map((p) => new URL(p, self.registration.scope).href));
    // 한 파일이 실패해도 설치 자체는 계속 진행한다(부분 캐시라도 오프라인에 도움이 됨).
    await Promise.all(urls.map((u) => cache.add(new Request(u, { cache: 'reload' })).catch(() => {})));
    // v0.27: 여기서 바로 건너뛰지(skipWaiting) 않고 대기한다.
    // 페이지가 '새 버전 · 새로고침' 알약으로 SKIP_WAITING을 보내면 그때 활성화한다.
  })());
});

self.addEventListener('message', (event) => {
  if (event.data && event.data.type === 'SKIP_WAITING') {
    self.skipWaiting();
  }
});

self.addEventListener('activate', (event) => {
  event.waitUntil((async () => {
    const keys = await caches.keys();
    await Promise.all(
      keys
        .filter((k) => k.indexOf('moment-timer-') === 0 && k !== CACHE_NAME)
        .map((k) => caches.delete(k))
    );
    await self.clients.claim();
  })());
});

self.addEventListener('fetch', (event) => {
  const req = event.request;
  if (req.method !== 'GET') return;

  let url;
  try { url = new URL(req.url); } catch (e) { return; }
  if (url.origin !== self.location.origin) return;                 // 외부 요청(방문자 API · Supabase)은 그대로 통과
  if (url.href.indexOf(self.registration.scope) !== 0) return;     // 이 앱 범위 밖은 건드리지 않음

  // 페이지 이동: 네트워크 우선 → 실패하면 캐시된 index.html
  if (req.mode === 'navigate') {
    event.respondWith((async () => {
      const cache = await caches.open(CACHE_NAME);
      try {
        const fresh = await fetch(req);
        if (fresh && fresh.ok) {
          cache.put(INDEX_URL, fresh.clone()).catch(() => {});
        }
        return fresh;
      } catch (e) {
        const cached = await cache.match(INDEX_URL, { ignoreSearch: true });
        if (cached) return cached;
        return new Response('오프라인 상태예요. 인터넷에 연결된 뒤 다시 열어 주세요.', {
          status: 503,
          headers: { 'Content-Type': 'text/plain; charset=utf-8' },
        });
      }
    })());
    return;
  }

  // 같은 출처 정적 자산: 캐시 먼저 → 없으면 네트워크에서 받아 캐시
  event.respondWith((async () => {
    const cache = await caches.open(CACHE_NAME);
    const cached = await cache.match(req, { ignoreSearch: true });
    if (cached) return cached;
    try {
      const res = await fetch(req);
      if (res && res.ok && res.type === 'basic') {
        cache.put(req, res.clone()).catch(() => {});
      }
      return res;
    } catch (e) {
      return new Response('', { status: 504 });
    }
  })());
});
