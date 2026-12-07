// README 의 대시보드 화면 다시 찍기: node dashboard-shots.mjs [출력 폴더]  (기본: docs/images)
// app/src/main/assets/ex/dashboard.html 을 고치지 않고 그대로 열어 밝게·어둡게 두 장을 찍는다.
// 데몬 API 는 가짜 응답으로 채운다 — 방·사람 이름과 ID 는 모두 누가 봐도 예시인 값만 쓴다.
// 화면은 글꼴 파일을 싣지 않으므로(기기가 오프라인일 수 있음) 찍을 때만 ./fonts/ 의 Pretendard · JetBrains Mono 를 넣는다.
// PLAYWRIGHT_CORE(playwright-core 의 index.js 경로 또는 패키지 이름), CHROMIUM_PATH 로 실행 환경을 정한다.
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const repo = path.resolve(here, "../../..");
const outDir = path.resolve(process.argv[2] ?? path.join(repo, "docs/images"));
const html = fs.readFileSync(path.join(repo, "app/src/main/assets/ex/dashboard.html"), "utf8");
const fontDir = path.join(here, "fonts");
const UNTIL = "messages"; // 머리부터 이 구획(최근 메시지)의 끝까지 찍는다

const now = Date.now();
const sec = (ago) => Math.floor((now - ago) / 1000);
const msgs = [
  { _id: 1006, created_at: sec(8e3), room_name: "테스트 방", chat_id: "1234", user_name: "예시 사용자", user_id: "1001", message: "!날씨 서울" },
  { _id: 1005, created_at: sec(9e3), room_name: "테스트 방", chat_id: "1234", user_name: "예시 봇", user_id: "1234", message: "서울: 맑음, 3°C" },
  { _id: 1004, created_at: sec(64e3), room_name: "예시 방 2", chat_id: "5678", user_name: "예시 사용자 2", user_id: "1002", message: "안녕하세요, 봇 시험 중입니다." },
  { _id: 1003, created_at: sec(190e3), room_name: "테스트 방", chat_id: "1234", user_name: "예시 사용자", user_id: "1001", message: "!도움말" },
  { _id: 1002, created_at: sec(195e3), room_name: "테스트 방", chat_id: "1234", user_name: "예시 봇", user_id: "1234", message: "쓸 수 있는 명령: !날씨, !도움말" },
];
const status = {
  db_observing: true, ws_subscribers: 1, bot_id_resolved: true, uptime_ms: 3 * 3600e3 + 720e3,
  sqlcipher: { loaded: true, source: "own-package", foreign: false, crypto_database_readable: true, crypto_user_database_readable: true },
  last_logs: msgs,
  logs: [{ timeMs: now - 3 * 3600e3, level: "INFO", source: "Iris", message: "example log line" }],
};
const info = {
  version: "0.2.0", bot_id: "1234",
  realtime: { mode: "inotify", effective_poll_ms: 1000, events: 1234, last_event_at_ms: now - 8000 },
  auth: { enabled: true, source: "generated" },
  tls: { enabled: true, fingerprint_sha256: Array(4).fill("12:34:56:78:9A:BC:DE:F0").join(":"), not_after_ms: now + 300 * 86400e3 },
  query_write_enabled: false,
  send: {
    confirm_timeout_ms: 10000, queue_timeout_ms: 60000, degraded_after: 3, queue_length: 0,
    text: { status: "ok", pending: 0, last_delivered_at_ms: now - 9000, consecutive_timeouts: 0, consecutive_failures: 0, delivered: 128, timeouts: 1, failures: 0,
      last_error: "no matching message in the chat within 10s of sending", last_error_at_ms: now - 2 * 3600e3 },
    media: { status: "ok", pending: 0, last_delivered_at_ms: now - 3600e3, consecutive_timeouts: 0, consecutive_failures: 0, delivered: 12, timeouts: 0, failures: 0 },
    unattributed_failures: 0,
  },
  kakao: {
    version_name: "26.1.0", version_code: 2610010, last_update_time: "2026-12-01 09:00:00", pid: 12345, process_start_ms: now - 5 * 3600e3,
    referer_source_mtime_ms: now - 5 * 3600e3, polls: 384, last_poll_at_ms: now - 12000, changes: 1, last_change: "process", last_change_at_ms: now - 5 * 3600e3, last_error: null,
  },
  sender: {
    referer_known: true, referer_hash: "sha256:1a2b3c4d5e6f", referer_changed_at_ms: null, referer_changes: 0, referer_sources: [],
    last_check_at_ms: now - 9000, read_failures: 0, last_error: null, recipient_id: "1234", recipient_id_changed_at_ms: null, recipient_id_changes: 0,
    refreshes: 2, last_refresh_reason: "kakao:process", last_refresh_at_ms: now - 5 * 3600e3,
  },
  sender_auto_refresh: { min_interval_ms: 30000, triggered: 0, skipped: 0, failures: 0 },
  logs: { ring_size: 5, ring_capacity: 1000, last_seq: 5 },
};
const logLines = [
  [3 * 3600e3 + 700e3, "INFO", "ExServer: https://0.0.0.0:3000 IrisAuth{enabled source=generated ready=true}"],
  [3 * 3600e3 + 690e3, "INFO", "SenderState: referer loaded sha256:1a2b3c4d5e6f"],
  [3 * 3600e3 + 680e3, "INFO", "KakaoState: version=26.1.0(2610010) lastUpdateTime=2026-12-01 09:00:00 pid=12345"],
  [9e3, "INFO", "JSON Data being sent: <omitted>"],
  [8e3, "INFO", "HTTP Response Body: <omitted>"],
];
const logs = { entries: logLines.map(([ago, level, message], i) => ({ seq: i + 1, time_ms: now - ago, level, message, request_id: null })), next: logLines.length, more: false, gap: false };
const config = { bot_name: "예시 봇", web_server_endpoint: "http://bot.example:5000/db", db_polling_rate: 1000, message_send_rate: 50, bot_http_port: 3000 };
const rooms = { rooms: [{ id: "1234", name: "테스트 방" }, { id: "5678", name: "예시 방 2" }] };
const fonts = {
  "/__f/m.otf": ["Pretendard-Medium.otf", "font/otf"],
  "/__f/b.otf": ["Pretendard-Bold.otf", "font/otf"],
  "/__f/j.woff": ["JetBrainsMono-Medium.woff", "font/woff"],
};
const fontCss = '<style>@font-face{font-family:"Pretendard";src:url(/__f/m.otf);font-weight:100 549}'
  + '@font-face{font-family:"Pretendard";src:url(/__f/b.otf);font-weight:550 900}'
  + '@font-face{font-family:"JetBrains Mono";src:url(/__f/j.woff);font-weight:100 900}</style></head>';

fs.mkdirSync(outDir, { recursive: true });
const pw = await import(process.env.PLAYWRIGHT_CORE ?? "playwright-core");
const { chromium } = pw.default ?? pw;
const browser = await chromium.launch(process.env.CHROMIUM_PATH ? { executablePath: process.env.CHROMIUM_PATH } : {});
for (const scheme of ["light", "dark"]) {
  const page = await browser.newPage({ viewport: { width: 1280, height: 2400 }, colorScheme: scheme, deviceScaleFactor: 1 });
  await page.route("**/*", (route) => {
    const u = new URL(route.request().url()).pathname;
    const json = (o) => route.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify(o) });
    if (u === "/dashboard") return route.fulfill({ status: 200, contentType: "text/html", body: html.replace("</head>", fontCss) });
    if (fonts[u]) {
      const file = path.join(fontDir, fonts[u][0]);
      return fs.existsSync(file) ? route.fulfill({ status: 200, contentType: fonts[u][1], body: fs.readFileSync(file) }) : route.fulfill({ status: 404, body: "" });
    }
    if (u === "/process-status") return json(status);
    if (u === "/ex/info") return json(info);
    if (u === "/config") return json(config);
    if (u.startsWith("/rooms")) return json(rooms);
    if (u === "/healthz") return route.fulfill({ status: 200, contentType: "text/plain", body: "ok" });
    if (u === "/ex/logs") return json(new URL(route.request().url()).searchParams.get("since") === "0" ? logs : { entries: [], next: logLines.length, more: false, gap: false });
    return route.fulfill({ status: 404, body: "" });
  });
  await page.goto("https://iris.example/dashboard");
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(1500);
  const height = await page.evaluate((id) => Math.ceil(document.getElementById(id).getBoundingClientRect().bottom + 32), UNTIL);
  await page.setViewportSize({ width: 1280, height });
  const out = path.join(outDir, `dashboard-${scheme}.png`);
  await page.screenshot({ path: out, clip: { x: 0, y: 0, width: 1280, height } });
  console.log(out);
  await page.close();
}
await browser.close();
