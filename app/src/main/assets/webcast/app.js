/* HyperCar 浏览器投屏 —— 浏览器端逻辑
 *
 * 职责：
 *   1. 通过 WebSocket 接收车机端推送的 fMP4（INIT / MEDIA 二进制帧）；
 *   2. 用 MediaSource + SourceBuffer（MSE）播放 H.264 视频；
 *   3. 把触摸/鼠标手势归一化后回传给车机端；
 *   4. 心跳、统计、断线重连。
 *
 * 兼容目标：Android 7~14 车机自带浏览器 / WebView（Chromium 内核）。
 * 语法约束：全部使用 ES5（var / function），不使用可选链、空值合并、箭头函数、
 *           模板字符串、顶层 await 等新语法；也不依赖 WebCodecs / WebGL。
 *
 * 帧格式（服务端 -> 浏览器，二进制，首字节为类型）：
 *   0x01 INIT  ：fMP4 init segment（ftyp + moov）
 *   0x02 MEDIA ：fMP4 媒体分片（moof + mdat）
 *
 * 回传格式（浏览器 -> 服务端，文本 JSON）：
 *   {"t":"hello","w":1920,"h":720}
 *   {"t":"touch","a":"down|move|up","x":0.5,"y":0.25,"id":0}
 *   {"t":"key","k":"back"}
 *   {"t":"ping","ts":1234567890}
 */
(function () {
  'use strict';

  /* ============================== 配置 ============================== */

  // SourceBuffer mime 回退链（由窄到宽；最后一个是不带 codecs 的兜底）
  var MIME_CANDIDATES = [
    'video/mp4; codecs="avc1.42E01F"',
    'video/mp4; codecs="avc1.4D401F"',
    'video/mp4'
  ];

  var MAX_PENDING = 120;          // 待 append 分片队列上限（防止内存爆掉）
  var KEEP_SECONDS = 30;          // buffered 总时长超过该值开始清理
  var KEEP_TAIL_SECONDS = 25;     // 清理时保留最近多少秒
  // 2026-12-16：实测稳态缓冲领先 0.6–1.3s，原 SEEK_LAG=1.5 每 10–20s 就 seek 一次（闪屏/EV waiting 循环）。
  // 现在落后超过 CATCHUP_LAG 用轻微加速播放追平（不 seek、不闪屏）；只有落后超过 SEEK_LAG（硬阈值，4s）才跳关键帧。
  var SEEK_LAG = 4.0;             // 硬追阈值：落后超过该秒数才跳到「最近的关键帧」
  var SEEK_TAIL = 0.15;           // seek 到 buffered 末尾往前多少秒（尽量靠近实时）
  var CATCHUP_LAG = 1.5;          // 超过该领先量开始加速追平
  var CATCHUP_EXIT = 0.6;         // 回落到该领先量以内恢复 1x
  var CATCHUP_MAX_EXTRA = 0.30;   // 最大加速 1.30x
  var CATCHUP_GAIN = 0.15;        // 每超出 1s 领先增加的播放速率
  var GAP_AHEAD = 0.8;            // 距 buffered 缺口不到该秒数就提前跳到缺口后的关键帧（避免撞缺口干等）
  var MOVE_THROTTLE = 16;         // move 事件节流（约 60Hz）
  var PING_INTERVAL = 2000;       // 心跳间隔
  var HUD_AUTO_HIDE = 5000;       // 浮层自动淡出延时
  var RECONNECT_BASE = 1000;      // 断线重连起始延时（指数退避到 RECONNECT_MAX）
  var RECONNECT_MAX = 5000;
  var FLOAT_STORE = 'webcast_float_pos';  // 悬浮工具条位置（归一化 0..1，随视口缩放）
  var FLOAT_MARGIN = 6;           // 悬浮钮离屏幕边缘的最小距离（px）
  var FLOAT_COLLAPSE_MS = 8000;   // 展开后无操作多少毫秒自动收起
  var FLOAT_DRAG_SLOP = 6;        // 按下后移动超过该距离才算拖动（否则算点击）
  var DIAG_INTERVAL = 3000;       // 浏览器端诊断上报间隔（ms）
  var FREEZE_MS = 1500;           // currentTime 连续这么久没前进就记为一次「卡住」
  var FRAG_STALL_MS = 1500;       // 这么久没收到媒体分片就记一次 NOFRAG
  var FREEZE_RECOVER_MS = 1500;   // 卡住这么久先自愈（缺口 seek / 重定位 / 断供请求 IDR）
  var FREEZE_RECONNECT_MS = 5000; // 卡住这么久直接重连（重建 WS + MSE）
  var CLIENT_KEYREQ_GAP_MS = 5000;      // 客户端「请求关键帧」限流（仅缺口/断供时）
  var RECOVER_RECONNECT_GAP_MS = 15000; // 自愈重连限流，避免连环重连
  var HEARTBEAT_STALE_MS = 5000;        // 超过这么久没收到 pong 才认为链路可能死了（源端静止仍要保持心跳）
  var IDLE_LEAD_TOLERANCE = 0.25;       // 播放头距 buffered.end 不超过该秒数 → 已追上源端
  var IDLE_GAP_GRACE_MS = 1500;         // 最近这么久内判定过源端静止 → 下一帧的大帧间隔不算解码停顿
  var FIRST_FRAME_WAIT_MS = 2500;       // 新客户端/无缓冲等待首帧：超过这么久仍无数据 → 请求关键帧
  var FIRST_FRAME_KEYREQ_GAP_MS = 2500; // 首帧等待期间的 keyframe 请求间隔
  var FIRST_FRAME_RECONNECT_MS = 8000;  // 首帧等待超过这么久 → 自愈重连（新连接会再触发服务端 IDR + 地图刷帧）

  /* ============================== DOM ============================== */

  var video = document.getElementById('v');
  var touchEl = document.getElementById('touch');
  var hud = document.getElementById('hud');
  var hint = document.getElementById('hint');
  var hintSub = document.getElementById('hint-sub');
  var elSt = document.getElementById('st');
  var elRes = document.getElementById('res');
  var elFps = document.getElementById('fps');
  var elRate = document.getElementById('rate');
  var elPing = document.getElementById('ping');
  var elBuff = document.getElementById('buf');
  var elDrop = document.getElementById('drop');
  var elFreeze = document.getElementById('freeze');
  var elNet = document.getElementById('net');

  var hintTitleEl = null;
  try {
    hintTitleEl = hint.querySelector('.hint-title');
  } catch (e) {
    hintTitleEl = null;
  }

  /* ============================== 状态 ============================== */

  // WebSocket
  var ws = null;
  var wsOpen = false;
  var reconnectTimer = null;
  var pingTimer = null;

  // MSE
  var fatal = false;              // 致命错误（不支持 MSE / 编码），停止后续处理
  var initData = null;            // 当前流的 init segment（ArrayBuffer）
  var mediaSource = null;
  var sourceBuffer = null;
  var sbUpdating = false;
  var pendingSegments = [];       // 待 append 的媒体分片（{buf, key, start}）
  var mimeIndex = 0;              // 当前使用的 mime 候选下标
  var objectUrl = null;
  var kickTimer = null;
  var quotaFails = 0;

  // 浏览器端诊断（经 WS 回传，手机日志里是 WEBCAST-CLIENT: ...）
  var recvWinFrags = 0;           // 本窗口收到的媒体分片数
  var recvWinBytes = 0;           // 本窗口收到的媒体字节数（含音频）
  var recvWinStart = 0;           // 本窗口起点
  var recvKbps = 0;               // 最近窗口的收流码率
  var lastFragAt = 0;             // 上次收到媒体分片的时间
  var seekCount = 0;              // 播放器追赶 seek 次数
  var freezeCount = 0;            // 卡顿次数（currentTime 停住 ≥ FREEZE_MS）
  var frozenMs = 0;               // 累计卡住时长
  var freezeStart = 0;            // 本次卡住起始（0=正常）
  var lastTickCt = -1;            // 上一秒的 currentTime
  var freezeRecoverTried = false; // 本次卡住是否已尝试过自愈
  var lastKeyReqAt = 0;           // 上次向手机请求关键帧的时间
  var lastRecoverReconnectAt = 0; // 上次自愈重连的时间
  var keyTimes = [];              // 已 append 的关键帧起始时间（秒，升序，来自分片 tfdt）
  var mediaTimescale = 90000;     // init 里 mdhd 的 timescale（我们的 muxer 是 90000；旧样本可能是 15360）
  var justAppended = null;        // 最近一次 appendBuffer 的分片元数据（updateend 时记账）
  var rvcLastAt = 0;              // 上一帧 rVFC 回调时间
  var rvcMaxGap = 0;              // 本窗口 rVFC 最大帧间隔（ms）
  var rvcStalls = 0;              // 本窗口帧间隔 > 500ms 次数
  var rvcWinFrames = 0;           // 本窗口 rVFC 帧数
  var netText = '--';             // HUD「网络」行文本
  var droppedFrames = 0;          // 解码器累计丢帧（getVideoPlaybackQuality）
  var totalVideoFrames = 0;       // 解码器累计帧数
  var lastEvtLogAt = {};          // 事件日志限流（key → 上次时间）
  var lastNoFragLogAt = 0;
  var lastPongAt = 0;             // 最近一次收到 pong 的时间（源端静止 vs 真断流的判据）
  var lastIdleAt = 0;             // 最近一次判定源端静止的时间
  var firstFrameWaitSince = 0;    // 首帧等待起点（0=已有缓冲/未在等待）
  var diagTimer = null;

  // 统计
  var statTimer = null;
  var statBytes = 0;
  var statStart = 0;
  var lastFrameCount = -1;
  // 音频抖动缓冲（2026-12-16 实测：原目标 60ms / 上限 400ms 在 WS 突发与主线程卡顿时频繁 underrun 与
  // 队列归零重叠 → 断断续续）。目标 180ms 抗抖动；领先超过 800ms 时丢弃新段（不再把排期归零与旧节点重叠）。
  var AUDIO_TARGET_DELAY = 0.18;
  var AUDIO_MAX_LEAD = 0.8;
  // 低延迟优先：UI 上的静音 / 调试 / 全屏开关
  var audioMuted = false;
  var debugHud = false;

  var audioCtx = null;
  var audioRate = 0;
  var audioChannels = 0;
  var audioQueueTime = 0;
  var audioNodes = [];
  var audioDropped = 0;      // 音频排队超上限被丢的段数（诊断）
  var audioUnderruns = 0;    // 新段到达时队列已空的次数（诊断：音频断音/欠载）
  var fpsValue = -1;
  var bitrate = 0;
  var rtt = -1;
  var rvfcSupported = false;      // requestVideoFrameCallback 可用时用它数帧
  var rvfcCount = 0;

  // HUD
  var hudTimer = null;

  // 触摸（最多两指）
  var slotFor = {};               // touch.identifier -> slot(0/1)
  var slotUsed = [false, false];
  var slotPoint = [null, null];   // 上一次归一化坐标
  var lastMoveAt = [0, 0];
  var pendingMove = [null, null];
  var moveTimer = [null, null];
  var mouseDown = false;

  /* ============================== 工具 ============================== */

  function now() {
    return Date.now ? Date.now() : new Date().getTime();
  }

  function clamp01(v) {
    if (v < 0) {
      return 0;
    }
    if (v > 1) {
      return 1;
    }
    return v;
  }

  function round4(v) {
    return Math.round(v * 10000) / 10000;
  }

  function getMediaSourceCtor() {
    if (window.MediaSource) {
      return window.MediaSource;
    }
    if (window.WebKitMediaSource) {
      return window.WebKitMediaSource;
    }
    if (window.webkitMediaSource) {
      return window.webkitMediaSource;
    }
    return null;
  }

  function createObjectUrl(obj) {
    try {
      if (window.URL && window.URL.createObjectURL) {
        return window.URL.createObjectURL(obj);
      }
      if (window.webkitURL && window.webkitURL.createObjectURL) {
        return window.webkitURL.createObjectURL(obj);
      }
    } catch (e) {
      return null;
    }
    return null;
  }

  function revokeObjectUrl(url) {
    try {
      if (!url) {
        return;
      }
      if (window.URL && window.URL.revokeObjectURL) {
        window.URL.revokeObjectURL(url);
      } else if (window.webkitURL && window.webkitURL.revokeObjectURL) {
        window.webkitURL.revokeObjectURL(url);
      }
    } catch (e) {
      /* ignore */
    }
  }

  /* ============================== 提示层 / 状态 ============================== */

  function showHint(title, sub) {
    if (hintTitleEl) {
      hintTitleEl.textContent = title || '';
    }
    hintSub.textContent = sub || '';
    hint.className = '';
  }

  function hideHint() {
    hint.className = 'hide';
  }

  function setStatus(text) {
    if (elSt) {
      elSt.textContent = text;
    }
  }

  function showFatal(title, sub) {
    fatal = true;
    pendingSegments = [];
    showHint(title, sub || '');
    setStatus('不支持');
  }

  /* ============================== HUD ============================== */

  function showHud() {
    if (!hud) {
      return;
    }
    hud.className = '';
    if (hudTimer) {
      clearTimeout(hudTimer);
      hudTimer = null;
    }
    if (debugHud) {
      // 调试模式：常显，不自动淡出
      return;
    }
    hudTimer = setTimeout(function () {
      hudTimer = null;
      fadeHud();
    }, HUD_AUTO_HIDE);
  }

  function setDebugHud(on) {
    debugHud = !!on;
    var btn = document.getElementById('btnDebug');
    if (btn) {
      btn.className = 'fbtn' + (debugHud ? ' on' : '');
    }
    if (debugHud) {
      showHud();
    } else {
      fadeHud();
    }
  }

  function toggleMute() {
    audioMuted = !audioMuted;
    var btn = document.getElementById('btnMute');
    if (btn) {
      btn.textContent = audioMuted ? '已静音' : '声音';
      btn.className = 'fbtn' + (audioMuted ? ' on' : '');
    }
    if (audioMuted && audioCtx) {
      // 立刻停掉已经排期的片段，避免静音后还响半秒
      try { audioCtx.suspend(); } catch (e) {}
    } else if (!audioMuted) {
      resumeAudio();
    }
    // 告诉手机端：静音期间别再编码/发送音频，省带宽也省电
    if (wsOpen) {
      send({ t: 'mute', on: audioMuted });
    }
  }

  function toggleFullscreen() {
    try {
      if (document.fullscreenElement || document.webkitFullscreenElement) {
        (document.exitFullscreen || document.webkitExitFullscreen).call(document);
        return;
      }
      var root = document.documentElement;
      var request = root.requestFullscreen || root.webkitRequestFullscreen || root.webkitRequestFullScreen;
      if (request) {
        var p = request.call(root);
        if (p && p.catch) {
          p.catch(function () {});
        }
      }
    } catch (e) {}
  }

  function fadeHud() {
    if (!hud) {
      return;
    }
    if (hudTimer) {
      clearTimeout(hudTimer);
      hudTimer = null;
    }
    hud.className = 'fade';
  }

  function formatBitrate(bps) {
    if (bps >= 1000 * 1000) {
      return (bps / (1000 * 1000)).toFixed(2) + ' Mbps';
    }
    if (bps >= 1000) {
      return Math.round(bps / 1000) + ' kbps';
    }
    if (bps > 0) {
      return Math.round(bps) + ' bps';
    }
    return '--';
  }

  function updateHud() {
    var vw = video.videoWidth || 0;
    var vh = video.videoHeight || 0;
    elRes.textContent = vw > 0 ? (vw + '×' + vh) : '--';
    elFps.textContent = fpsValue >= 0 ? fpsValue.toFixed(1) : '--';
    elRate.textContent = formatBitrate(bitrate);
    elPing.textContent = rtt >= 0 ? (Math.round(rtt) + ' ms') : '--';
    var info = bufferedInfo();
    var leadMs = info ? Math.max(0, Math.round((info.end - video.currentTime) * 1000)) : 0;
    if (elBuff) {
      elBuff.textContent = leadMs + ' ms' + (info && info.ranges > 1 ? ' / ' + info.ranges + ' 段' : '');
    }
    if (elDrop) {
      // 这台车机浏览器上 getVideoPlaybackQuality 恒返回 0（tf=0）时，改用 rVFC 最大帧间隔。
      elDrop.textContent = totalVideoFrames > 0
        ? (droppedFrames + ' 帧')
        : (rvcMaxGap > 0 ? ('间隔 ' + Math.round(rvcMaxGap) + ' ms') : '--');
    }
    if (elFreeze) {
      elFreeze.textContent = freezeCount + ' 次 / ' + (frozenMs / 1000).toFixed(1) + ' s';
    }
    if (elNet) {
      elNet.textContent = netText;
    }
  }

  /* ============================== 视频 / MSE ============================== */

  function tryPlay() {
    if (!video || !video.paused) {
      return;
    }
    try {
      var p = video.play();
      // 老浏览器可能返回 undefined；新浏览器返回 Promise，拒绝时静默（muted 下一般不会失败）
      if (p && typeof p.catch === 'function') {
        p.catch(function () { /* ignore */ });
      }
    } catch (e) {
      /* ignore */
    }
  }

  function bufferedInfo() {
    var b = null;
    try {
      b = video.buffered;
    } catch (e) {
      return null;
    }
    if (!b || !b.length) {
      return null;
    }
    var n = b.length;
    var start = 0;
    var end = 0;
    var lastStart = 0;
    var firstEnd = 0;
    try {
      start = b.start(0);
      end = b.end(n - 1);
      lastStart = b.start(n - 1);
      firstEnd = b.end(0);
    } catch (e2) {
      return null;
    }
    if (!(end > start)) {
      return null;
    }
    return { start: start, end: end, total: end - start, ranges: n, lastStart: lastStart, firstEnd: firstEnd };
  }

  function destroySourceBuffer() {
    sbUpdating = false;
    sourceBuffer = null;
    if (kickTimer) {
      clearTimeout(kickTimer);
      kickTimer = null;
    }
  }

  // 新建 MediaSource；keepPending=true 时保留待播放分片（编码回退场景）。
  function resetMedia(keepPending) {
    if (fatal) {
      return;
    }
    clog('reset', 'RESET mime=' + mimeIndex + ' keepPending=' + (keepPending ? 1 : 0));
    var Ctor = getMediaSourceCtor();
    if (!Ctor) {
      showFatal('此浏览器不支持 MSE，请安装 Chrome');
      return;
    }

    destroySourceBuffer();
    if (!keepPending) {
      pendingSegments = [];
    }
    // 新 MSE 时间轴从 init 重新开始：旧的关键帧位置全部作废（keepPending 的分片会在 append 时重新记账）
    keyTimes = [];
    justAppended = null;
    quotaFails = 0;
    lastIdleAt = 0;
    firstFrameWaitSince = 0;
    setPlaybackRate(1.0);

    var oldUrl = objectUrl;
    objectUrl = null;

    try {
      if (mediaSource && mediaSource.readyState === 'open') {
        mediaSource.endOfStream();
      }
    } catch (e) {
      /* ignore */
    }

    var ms = null;
    try {
      ms = new Ctor();
    } catch (e2) {
      ms = null;
    }
    if (!ms) {
      showFatal('MSE 初始化失败', '请升级浏览器后重试');
      return;
    }
    mediaSource = ms;

    try {
      ms.addEventListener('sourceopen', onSourceOpen, false);
    } catch (e3) {
      /* ignore */
    }

    var url = createObjectUrl(ms);
    if (!url) {
      showFatal('MSE 初始化失败', '无法创建 MediaSource URL');
      return;
    }
    objectUrl = url;
    video.src = url;

    if (oldUrl) {
      revokeObjectUrl(oldUrl);
    }

    tryPlay();
  }

  function onSourceOpen() {
    if (!mediaSource || mediaSource.readyState !== 'open') {
      return;
    }
    tryAttachSourceBuffer();
  }

  function attachSourceBufferEvents(sb) {
    sb.addEventListener('updateend', function () {
      if (sb === sourceBuffer) {
        onUpdateEnd();
      }
    }, false);

    sb.addEventListener('error', function () {
      if (sb === sourceBuffer) {
        onAppendFailure({ name: 'SourceBufferError' });
      }
    }, false);

    sb.addEventListener('abort', function () {
      if (sb === sourceBuffer) {
        sbUpdating = false;
        kick();
      }
    }, false);
  }

  // 依次尝试 MIME_CANDIDATES，成功则 append init，之后由 updateend 冲刷排队分片。
  function tryAttachSourceBuffer() {
    if (fatal || !mediaSource || mediaSource.readyState !== 'open') {
      return;
    }
    var Ctor = getMediaSourceCtor();

    while (mimeIndex < MIME_CANDIDATES.length) {
      var mime = MIME_CANDIDATES[mimeIndex];
      var supported = true;
      if (Ctor && typeof Ctor.isTypeSupported === 'function') {
        try {
          supported = Ctor.isTypeSupported(mime);
        } catch (e) {
          supported = true;
        }
      }
      if (!supported) {
        mimeIndex++;
        continue;
      }

      var sb = null;
      try {
        sb = mediaSource.addSourceBuffer(mime);
      } catch (e2) {
        sb = null;
      }
      if (!sb) {
        mimeIndex++;
        continue;
      }

      sourceBuffer = sb;
      sbUpdating = false;
      attachSourceBufferEvents(sb);

      if (initData) {
        appendNow({ buf: initData, key: false, start: -1 });
      } else {
        kick();
      }
      return;
    }

    if (mimeIndex > 0) {
      showFatal('视频格式不支持', '浏览器无法解码当前 H.264 码流');
    } else {
      showFatal('此浏览器不支持 MSE，请安装 Chrome');
    }
  }

  // 队列里存 {buf, key, start}：key/start 来自服务端分片类型（0x05=关键帧）与 tfdt 解析
  function queueSegment(seg) {
    pendingSegments.push(seg);
    while (pendingSegments.length > MAX_PENDING) {
      pendingSegments.shift();
    }
  }

  // 当前无法 append 时，安排一次稍后的冲刷（避免死等 updateend）
  function kick() {
    if (kickTimer || fatal) {
      return;
    }
    kickTimer = setTimeout(function () {
      kickTimer = null;
      if (!sbUpdating) {
        flushQueue();
      }
    }, 40);
  }

  function flushQueue() {
    if (fatal || sbUpdating || !sourceBuffer || !mediaSource || mediaSource.readyState !== 'open') {
      return;
    }
    if (!pendingSegments.length) {
      return;
    }
    appendNow(pendingSegments.shift());
  }

  function appendNow(seg) {
    if (fatal || !seg || !seg.buf) {
      return;
    }
    if (!sourceBuffer || !mediaSource || mediaSource.readyState !== 'open' || sbUpdating) {
      queueSegment(seg);
      kick();
      return;
    }

    sbUpdating = true;
    try {
      justAppended = seg;
      sourceBuffer.appendBuffer(seg.buf);
    } catch (e) {
      justAppended = null;
      sbUpdating = false;
      var name = e && e.name ? e.name : '';
      if (name === 'QuotaExceededError') {
        quotaFails++;
        clog('quota', 'QUOTA pq=' + pendingSegments.length + ' qf=' + quotaFails);
        if (quotaFails > 8) {
          quotaFails = 0;
          resetMedia(false);
          return;
        }
        if (forceTrim()) {
          queueSegment(seg);
          kick();
        } else {
          // 清不掉就丢最旧的，保最新画面
          while (pendingSegments.length > 8) {
            pendingSegments.shift();
          }
          queueSegment(seg);
          kick();
        }
      } else if (name === 'InvalidStateError') {
        queueSegment(seg);
        kick();
      } else {
        onAppendFailure(e);
      }
    }
  }

  function onUpdateEnd() {
    sbUpdating = false;
    if (justAppended) {
      // 关键帧分片成功 append 后记下它的起始时间（seek 只跳到关键帧，避免从 GOP 中间解码）
      if (justAppended.key && justAppended.start >= 0) {
        keyTimes.push(justAppended.start);
        if (keyTimes.length > 80) {
          keyTimes.shift();
        }
      }
      justAppended = null;
    }
    if (!fatal && pendingSegments.length) {
      flushQueue();
    }
    if (!sbUpdating) {
      manageBuffer();
    }
  }

  function onAppendFailure(err) {
    if (fatal) {
      return;
    }
    clog('appendfail', 'APPENDFAIL ' + (err && err.name ? err.name : '?') + ' msg=' +
      (err && err.message ? String(err.message).slice(0, 60) : ''));
    sbUpdating = false;
    if (wsOpen && now() - lastKeyReqAt >= CLIENT_KEYREQ_GAP_MS) {
      // append 失败后 SourceBuffer 可能已失步：请求一个关键帧；限流，避免失败循环里狂发
      lastKeyReqAt = now();
      send({ t: 'keyframe' });
      clog('keyreq', 'KEYREQ appendfail');
    }
    if (mimeIndex + 1 < MIME_CANDIDATES.length) {
      // mime 回退：保留排队中的媒体分片，重建 MediaSource 后用新 mime 重新 append init
      mimeIndex++;
      setStatus('切换编码');
      resetMedia(true);
    } else {
      var name = err && err.name ? (' (' + err.name + ')') : '';
      showFatal('视频解码失败', '浏览器不支持该 H.264 编码' + name);
    }
  }

  /* ---- 关键帧位置：服务端 0x05 分片 = 从关键帧开始；起始时间从分片 tfdt 解析 ---- */

  // 解析 fMP4 分片的 tfdt（baseMediaDecodeTime，90kHz → 秒）；找不到返回 -1
  function fragStartSec(buf) {
    try {
      var u8 = new Uint8Array(buf);
      var dv = new DataView(buf);
      var u32 = function (o) {
        return dv.getUint32(o) * 4294967296 + dv.getUint32(o + 4);
      };
      var fourcc = function (o) {
        return String.fromCharCode(u8[o], u8[o + 1], u8[o + 2], u8[o + 3]);
      };
      var off = 0;
      while (off + 8 <= u8.length) {
        var size = dv.getUint32(off);
        if (size < 8) {
          break;
        }
        if (fourcc(off + 4) === 'moof') {
          var moofEnd = Math.min(off + size, u8.length);
          var p = off + 8;
          while (p + 8 <= moofEnd) {
            var sz = dv.getUint32(p);
            if (sz < 8) {
              break;
            }
            if (fourcc(p + 4) === 'traf') {
              var trafEnd = Math.min(p + sz, moofEnd);
              var q = p + 8;
              while (q + 8 <= trafEnd) {
                var s2 = dv.getUint32(q);
                if (s2 < 8) {
                  break;
                }
                if (fourcc(q + 4) === 'tfdt') {
                  var ver = u8[q + 8];
                  var base = ver === 1 ? u32(q + 12) : dv.getUint32(q + 12);
                  return base / mediaTimescale;
                }
                q += s2;
              }
            }
            p += sz;
          }
        }
        off += size;
      }
    } catch (e) {}
    return -1;
  }

  // 最近的关键帧起始时间（≤ limit 且 ≥ minStart）；没有返回 -1
  function latestKeyframeAtOrBefore(limit, minStart) {
    for (var i = keyTimes.length - 1; i >= 0; i--) {
      var k = keyTimes[i];
      if (k > limit + 0.001) {
        continue;
      }
      if (k < minStart) {
        return -1;
      }
      return k;
    }
    return -1;
  }

  // 第一个 ≥ after 的关键帧（且 ≤ limit）；没有返回 -1
  function firstKeyframeAtOrAfter(after, limit) {
    for (var i = 0; i < keyTimes.length; i++) {
      var k = keyTimes[i];
      if (k < after - 0.05) {
        continue;
      }
      if (k > limit + 0.001) {
        return -1;
      }
      return k;
    }
    return -1;
  }

  // 某个 buffered 区间内的第一个关键帧（严格落在 [start, end]，用于跨缺口 seek，避免跳到旧区间/键帧外）
  function firstKeyframeInRange(start, end) {
    for (var i = 0; i < keyTimes.length; i++) {
      var k = keyTimes[i];
      if (k < start - 0.005) {
        continue;
      }
      if (k > end + 0.001) {
        return -1;
      }
      return k;
    }
    return -1;
  }

  function pruneKeyTimes(before) {
    while (keyTimes.length && keyTimes[0] < before) {
      keyTimes.shift();
    }
  }

  // 统一的 seek 入口：计数 + 日志 + 播放
  function seekTo(target, reason) {
    if (!video || target < 0 || !isFinite(target)) {
      return false;
    }
    if (Math.abs(target - video.currentTime) <= 0.05) {
      return false;
    }
    var info = bufferedInfo();
    seekCount++;
    setPlaybackRate(1.0);
    clog('seek', 'SEEK ' + reason + ' ct=' + video.currentTime.toFixed(2) + ' target=' + target.toFixed(2) +
      ' lag=' + (info ? Math.round((info.end - video.currentTime) * 1000) : -1) + 'ms' +
      ' br=' + (info ? info.ranges : 0) + ' pq=' + pendingSegments.length);
    try {
      video.currentTime = target;
    } catch (e) {
      return false;
    }
    tryPlay();
    return true;
  }

  // 数据够、播放头不走（解码/管线停顿）：先轻微重定位触发重新解码，还不行交给重连兜底
  function recoverStall() {
    setPlaybackRate(1.0);
    try {
      video.currentTime = video.currentTime + 0.05;
    } catch (e) {}
    tryPlay();
  }

  /** 追平速率：落后超过 CATCHUP_LAG 时轻微加速（≤1.30x）；回落到 CATCHUP_EXIT 内恢复 1x。不 seek、不闪屏。 */
  function setPlaybackRate(rate) {
    if (!video) {
      return;
    }
    var r = Math.round(rate * 100) / 100;
    if (Math.abs((video.playbackRate || 1) - r) < 0.01) {
      return;
    }
    try {
      video.playbackRate = r;
    } catch (e) {}
  }

  function updateCatchupRate(lagSec) {
    if (!video) {
      return;
    }
    if (video.paused || video.readyState < 2) {
      // 暂停/等缓冲时不要预先把速率调到 1.3x，否则恢复播放瞬间会快放。
      setPlaybackRate(1.0);
      return;
    }
    var rate = 1.0;
    if (lagSec > CATCHUP_LAG) {
      rate = 1.0 + Math.min(CATCHUP_MAX_EXTRA, (lagSec - CATCHUP_LAG) * CATCHUP_GAIN);
    } else if (lagSec > CATCHUP_EXIT) {
      rate = video.playbackRate || 1.0;
    }
    setPlaybackRate(rate);
  }

  // 缓冲区管理：缺口恢复 + 追到关键帧 + 清理旧数据
  function manageBuffer() {
    if (fatal || sbUpdating || !sourceBuffer || !mediaSource || mediaSource.readyState !== 'open') {
      return;
    }
    var info = bufferedInfo();
    if (!info) {
      return;
    }

    // 新页面接管运行中的会话 / 服务端时间轴跳变：新 MSE 的 currentTime 从 0 开始，而 buffered 可能从
    // 几十~几百秒开始；不立即对齐会一直 waiting，并在 1.5s/5s 后触发 recover-stall 的 seek（黑屏/闪屏）。
    // 直接跳到 buffered.start（不计 seek/冻结）；正常情况下 start≈0，不会触发。
    if (info.start > 0.05 && video.currentTime < info.start - 0.03) {
      var jumpTo = info.start + 0.02;
      setPlaybackRate(1.0);
      try {
        video.currentTime = jumpTo;
      } catch (e) {}
      clog('sync', 'SYNC start=' + info.start.toFixed(2) + ' ct->' + jumpTo.toFixed(2));
      info = bufferedInfo();
      if (!info) {
        return;
      }
    }

    if (info.ranges > 1) {
      clog('gap', 'GAP ranges=' + info.ranges + ' start=' + info.start.toFixed(2) + ' end=' + info.end.toFixed(2) +
        ' ct=' + video.currentTime.toFixed(2) + ' lead=' + Math.round((info.end - video.currentTime) * 1000) + 'ms');
    }

    // 0) 有缺口：当前区间快播完时，直接跳到缺口之后的第一个关键帧（而不是撞上缺口干等）。
    //    关键帧必须落在新 buffered 区间内（lastStart..end）：跳到旧区间/缺失区间会从 GOP 中间解码 → 花屏/绿屏。
    if (info.ranges > 1 && video.currentTime < info.lastStart - 0.05) {
      if (info.lastStart - video.currentTime <= GAP_AHEAD || info.firstEnd - video.currentTime <= 0.25) {
        var gapTarget = firstKeyframeInRange(info.lastStart, info.end - 0.02);
        if (gapTarget < 0 && !keyTimes.length) {
          // 旧服务端/异常流没有关键帧信息：退回区间起点（有 IDR 时服务端已保证区间起点是键帧）。
          gapTarget = info.lastStart;
        }
        if (gapTarget > 0) {
          if (seekTo(gapTarget, 'gap')) {
            info = bufferedInfo();
            if (!info) {
              return;
            }
          }
        } else if (now() - lastKeyReqAt >= 2000) {
          // 新区间还没有关键帧：请求 IDR；它到达后 keyTimes 更新，再跳。
          lastKeyReqAt = now();
          send({ t: 'keyframe' });
          clog('keyreq', 'KEYREQ gap keyframe');
        }
      }
    }

    // 1) 落后：先轻微加速追平（不 seek、不闪屏）；只有超过硬阈值 SEEK_LAG 才跳关键帧。
    var lagNow = info.end - video.currentTime;
    if (lagNow > SEEK_LAG) {
      var target = latestKeyframeAtOrBefore(info.end - SEEK_TAIL, info.start + 0.05);
      var hasKeyInfo = keyTimes.length > 0;
      if (target < 0 || target <= video.currentTime + 0.05) {
        if (!hasKeyInfo) {
          // 兜底（旧服务端/异常流）：没有关键帧信息时，退回跳到 buffered 末尾附近
          target = info.end - SEEK_TAIL;
          if (target <= info.start) {
            target = info.start;
          }
        } else {
          // 缓冲里没有更靠后的关键帧：不能盲目 seek（会丢缓冲、反复重解码）。
          // 自然 GOP 在低帧率下可能被编码器拉长到 10–20s，所以请求手机立刻出一个 IDR；
          // 它到达并被 append 后，下一次 manageBuffer 会跳到它（追回延迟）。
          target = -1;
          if (now() - lastKeyReqAt >= 2000) {
            lastKeyReqAt = now();
            send({ t: 'keyframe' });
            clog('keyreq', 'KEYREQ catchup lag=' + Math.round(lagNow * 1000) +
              'ms ct=' + video.currentTime.toFixed(2));
          }
        }
      }
      if (target > 0 && target - video.currentTime > 0.05) {
        seekTo(target, 'lag');
      }
      info = bufferedInfo();
      if (!info) {
        return;
      }
      updateCatchupRate(0);
    } else {
      updateCatchupRate(lagNow);
    }

    // 2) 保留最近约 KEEP_TAIL_SECONDS 秒，清掉更老的（只清当前播放位置之前的）
    if (info.total > KEEP_SECONDS) {
      var keepFrom = Math.min(info.end - KEEP_TAIL_SECONDS, video.currentTime - 1);
      if (keepFrom > info.start + 1) {
        sbUpdating = true;
        try {
          sourceBuffer.remove(info.start, keepFrom);
          pruneKeyTimes(keepFrom);
        } catch (e2) {
          sbUpdating = false;
        }
      }
    }
  }

  // 缓冲区满了（append 抛 QuotaExceededError）时强制清理播放位置之前的数据。
  // 返回 true 表示已发起 remove（updateend 后会继续冲刷队列）。
  function forceTrim() {
    if (fatal || sbUpdating || !sourceBuffer || !mediaSource || mediaSource.readyState !== 'open') {
      return false;
    }
    var info = bufferedInfo();
    if (!info) {
      return false;
    }
    var keepFrom = Math.min(info.end - 2, video.currentTime - 1);
    if (keepFrom <= info.start + 0.5) {
      return false;
    }
    sbUpdating = true;
    try {
      sourceBuffer.remove(info.start, keepFrom);
      pruneKeyTimes(keepFrom);
    } catch (e) {
      sbUpdating = false;
      return false;
    }
    return true;
  }

  /* ============================== 帧分发 ============================== */

  function onFrameBuffer(buf) {
    if (!buf || buf.byteLength < 2) {
      return;
    }
    var type = 0;
    try {
      type = new Uint8Array(buf, 0, 1)[0];
    } catch (e) {
      return;
    }
    var payload = buf.slice(1);
    if (type === 2 || type === 4 || type === 5) {
      recvWinBytes += buf.byteLength;
    }
    if (type === 2 || type === 5) {
      recvWinFrags++;
      lastFragAt = now();
    }
    if (type === 1) {
      onInitSegment(payload);
    } else if (type === 2 || type === 5) {
      // 0x05 = 关键帧起始分片（2026-12-15 起分片按 150ms 攒，不一定从关键帧开始）
      onMediaSegment(payload, type === 5);
    } else if (type === 3) {
      onAudioFormat(payload);
    } else if (type === 4) {
      onAudioPcm(payload);
    }
  }

  /* ============================== 音频 ============================== */
  // 三种形态（由服务端 0x03 格式帧里的 codecId 决定）：
  //   0 = 裸 PCM int16 小端（兜底）
  //   1 = 每段一个 Ogg Opus 流（默认，24~160 kbps）
  //   2 = 每段一个 FLAC 文件（带宽充裕时的无损）
  // Opus/FLAC 走 `decodeAudioData`（非安全上下文里 WebCodecs 不可用），
  // 解码是异步的，必须串成 Promise 链才能保证播放顺序。

  var AUDIO_CODEC_PCM = 0;
  var AUDIO_CODEC_OGG_OPUS = 1;
  var AUDIO_CODEC_FLAC = 2;
  var audioCodec = -1;
  var audioDecodeChain = Promise.resolve();
  var audioPending = 0;
  var audioFailedCodecs = {};
  var audioLabel = '';

  function onAudioFormat(payload) {
    if (payload.byteLength < 9) {
      return;
    }
    var dv = new DataView(payload);
    var codec = dv.getUint8(0);
    var rate = dv.getUint32(1);
    var ch = dv.getUint32(5);
    if (rate < 8000 || rate > 192000 || ch < 1 || ch > 2) {
      return;
    }
    if (audioCodec === codec && audioRate === rate && audioChannels === ch) {
      return;
    }
    // 换编码/采样率：旧的解码链和排期全部作废，避免两种格式串在一起
    audioCodec = codec;
    audioRate = rate;
    audioChannels = ch;
    clog('audiofmt', 'AUDIOFMT codec=' + codec + ' rate=' + rate + ' ch=' + ch);
    audioQueueTime = 0;
    audioDecodeChain = Promise.resolve();
    audioPending = 0;
    if (audioCtx && audioCtx.sampleRate !== rate) {
      try { audioCtx.close(); } catch (e) {}
      audioCtx = null;
    }
  }

  function ensureAudioCtx() {
    if (audioCtx) {
      return audioCtx;
    }
    var Ctor = window.AudioContext || window.webkitAudioContext;
    if (!Ctor || !audioRate) {
      return null;
    }
    try {
      audioCtx = new Ctor({ sampleRate: audioRate });
    } catch (e) {
      try { audioCtx = new Ctor(); } catch (e2) { return null; }
    }
    audioQueueTime = 0;
    return audioCtx;
  }

  /** 把解出来的 AudioBuffer 排到播放队列末尾（音画同步靠它，不能乱序）。 */
  function scheduleDecodedBuffer(ctx, buffer) {
    if (!ctx || ctx !== audioCtx || !buffer) {
      return;
    }
    var src = ctx.createBufferSource();
    src.buffer = buffer;
    src.connect(ctx.destination);
    var now = ctx.currentTime;
    if (audioQueueTime && audioQueueTime - now > AUDIO_MAX_LEAD) {
      // 排队领先超过上限（突发到达/主线程卡顿后一次解出多段）：丢这一段（每段自包含、不影响后续解码），
      // 让队列自然回落。旧实现把 audioQueueTime 归零再从 now+delay 排期，会和仍在播放的旧节点重叠 → 叠音/断音。
      audioDropped++;
      return;
    }
    if (audioQueueTime > 0 && audioQueueTime < now - 0.05) {
      audioUnderruns++;
    }
    var target = audioQueueTime > now ? audioQueueTime : now + AUDIO_TARGET_DELAY;
    try {
      src.start(target);
    } catch (e) {
      return;
    }
    audioQueueTime = target + buffer.duration;
    audioNodes.push(src);
    src.onended = function () {
      var index = audioNodes.indexOf(src);
      if (index >= 0) {
        audioNodes.splice(index, 1);
      }
    };
    // 只保留队列里最近 40 个节点，防止长时间播放后数组无限增长
    while (audioNodes.length > 40) {
      audioNodes.shift();
    }
  }

  function onAudioPcm(payload) {
    if (audioMuted) {
      // 用户把网页静音了：直接丢掉音频，不再占用 JS/音频线程，
      // 这样手机侧可以把声音交给蓝牙等其它通道。
      return;
    }
    if (!audioRate || !audioChannels || payload.byteLength < 4) {
      return;
    }
    if (audioCodec === AUDIO_CODEC_OGG_OPUS || audioCodec === AUDIO_CODEC_FLAC) {
      // 积压超过 12 段（约 1 秒）就丢，延迟优先；解码链保持串行
      if (audioPending > 12 || audioFailedCodecs[audioCodec]) {
        return;
      }
      var copy = new ArrayBuffer(payload.byteLength);
      new Uint8Array(copy).set(new Uint8Array(payload));
      audioPending++;
      audioDecodeChain = audioDecodeChain.then(function () {
        return decodeChunk(copy);
      }).catch(function () {}).then(function () {
        audioPending--;
      });
      return;
    }
    // 裸 PCM 路径：直接转 Float32 排期，无需解码
    var ctx = ensureAudioCtx();
    if (!ctx) {
      return;
    }
    if (ctx.state === 'suspended') {
      // 自动播放策略：没有用户手势时先挂起，等第一次点击再 resume（见 onMouseDown/touchstart）
      return;
    }
    var frameCount = Math.floor(payload.byteLength / (2 * audioChannels));
    if (frameCount <= 0) {
      return;
    }
    var view = new DataView(payload);
    var buffer = ctx.createBuffer(audioChannels, frameCount, audioRate);
    for (var ch = 0; ch < audioChannels; ch++) {
      var channel = buffer.getChannelData(ch);
      for (var i = 0; i < frameCount; i++) {
        // int16 小端 → [-1,1)
        channel[i] = view.getInt16((i * audioChannels + ch) * 2, true) / 32768;
      }
    }
    scheduleDecodedBuffer(ctx, buffer);
  }

  /** 解一段 Ogg Opus / FLAC；失败时上报服务端（它会退回 PCM）。 */
  function decodeChunk(buf) {
    if (audioFailedCodecs[audioCodec]) {
      return Promise.resolve();
    }
    var ctx = ensureAudioCtx();
    if (!ctx) {
      reportAudioFail();
      return Promise.resolve();
    }
    return new Promise(function (resolve) {
      var finished = false;
      function ok(decoded) {
        if (finished) return;
        finished = true;
        if (decoded) {
          scheduleDecodedBuffer(ctx, decoded);
        }
        resolve();
      }
      function bad() {
        if (finished) return;
        finished = true;
        reportAudioFail();
        resolve();
      }
      if (ctx.state === 'suspended') {
        // 还没拿到用户手势：先不消费，等下次（丢这一段，不阻塞队列）
        finished = true;
        resolve();
        return;
      }
      try {
        var p = ctx.decodeAudioData(buf, ok, bad);
        if (p && typeof p.then === 'function') {
          p.then(ok).catch(bad);
        }
      } catch (e) {
        bad();
      }
    });
  }

  function reportAudioFail() {
    if (audioFailedCodecs[audioCodec]) {
      return;
    }
    audioFailedCodecs[audioCodec] = true;
    clog('audiofail', 'AUDIOFAIL codec=' + audioCodec);
    if (wsOpen) {
      send({ t: 'audioFail', codec: audioCodec });
    }
  }

  function resumeAudio() {
    var ctx = ensureAudioCtx();
    if (ctx && ctx.state === 'suspended') {
      try { ctx.resume(); } catch (e) {}
    }
  }

  // 从 init（ftyp+moov）的 mdhd 里读 timescale：分片 tfdt 的单位
  function parseMdhdTimescale(buf) {
    try {
      var u8 = new Uint8Array(buf);
      var dv = new DataView(buf);
      var text = String.fromCharCode.apply(null, u8);
      var i = text.indexOf('mdhd');
      if (i < 0) {
        return 0;
      }
      var version = u8[i + 4];
      var value = version === 1 ? dv.getUint32(i + 24) : dv.getUint32(i + 16);
      return value > 0 && value < 1000000 ? value : 0;
    } catch (e) {
      return 0;
    }
  }

  function onInitSegment(payload) {
    if (fatal) {
      return;
    }
    var ts = parseMdhdTimescale(payload);
    if (ts > 0) {
      mediaTimescale = ts;
    }
    clog('init', 'INIT ' + payload.byteLength + 'B');
    initData = payload;
    // 新的 init 意味着新的视频流（首次连接 / 重连 / 编码参数变化）→ 重建 MSE
    resetMedia(false);
  }

  function onMediaSegment(payload, isKey) {
    statBytes += payload.byteLength;
    if (fatal) {
      return;
    }
    if (!initData) {
      // 还没收到 init（正常由服务端先发），先丢弃，等 init 到达重建后再收后续分片
      return;
    }
    var seg = { buf: payload, key: !!isKey, start: fragStartSec(payload) };
    if (!sourceBuffer || sbUpdating || !mediaSource || mediaSource.readyState !== 'open') {
      queueSegment(seg);
      kick();
      return;
    }
    appendNow(seg);
  }

  /* ============================== 统计 ============================== */

  // 新浏览器：requestVideoFrameCallback 逐帧计数（最可靠）
  function initFrameCounter() {
    if (!video || typeof video.requestVideoFrameCallback !== 'function') {
      return;
    }
    rvfcSupported = true;
    var step = function () {
      rvfcCount++;
      rvcWinFrames++;
      var tNow = now();
      if (rvcLastAt && !document.hidden && !video.paused) {
        var gap = tNow - rvcLastAt;
        // 源端静止期间没有帧回调；下一帧到来时的间隔由「静止」造成，不算解码停顿。
        // 最近 IDLE_GAP_GRACE_MS 内判定过源端静止 → 忽略这次 gap（真卡顿时 lastIdleAt 早已过期）。
        var fromIdle = lastIdleAt && (tNow - lastIdleAt) <= IDLE_GAP_GRACE_MS;
        if (gap > 0 && !fromIdle) {
          if (gap > rvcMaxGap) {
            rvcMaxGap = gap;
          }
          if (gap > 1000) {
            // 静止界面本来就只有 2–4fps（间隔 250–500ms 属正常），>1s 才算帧停顿
            rvcStalls++;
          }
        }
      }
      rvcLastAt = tNow;
      if (typeof video.requestVideoFrameCallback === 'function') {
        try {
          video.requestVideoFrameCallback(step);
        } catch (e) {
          /* ignore */
        }
      }
    };
    try {
      video.requestVideoFrameCallback(step);
    } catch (e2) {
      rvfcSupported = false;
    }
  }

  function totalFrames() {
    if (rvfcSupported) {
      return rvfcCount;
    }
    try {
      if (video.getVideoPlaybackQuality) {
        return video.getVideoPlaybackQuality().totalVideoFrames;
      }
      if (typeof video.webkitDecodedFrameCount === 'number') {
        return video.webkitDecodedFrameCount;
      }
    } catch (e) {
      /* ignore */
    }
    return -1;
  }

  /**
   * 源端静止（Source Idle）：WS 心跳正常、待 append 为空、无多段缺口、播放头已贴住缓冲末尾。
   *
   * 全屏地图/锁屏暂停渲染时编码器合法地不出新帧；此时 MSE 播到 buffered.end、video.paused 仍为 false，
   * currentTime 停住是正常现象——不是卡死/断流，不能计入 FREEZE，更不能触发 reconnectNow() 黑屏重连。
   * 心跳超时（>=HEARTBEAT_STALE_MS）、仍有未消费积压或时间轴缺口时返回 false，按真卡顿处理。
   */
  function sourceIdle(t) {
    if (!wsOpen || !video || document.hidden) {
      return false;
    }
    if (!lastPongAt || t - lastPongAt >= HEARTBEAT_STALE_MS) {
      return false;
    }
    if (pendingSegments.length > 0 || sbUpdating) {
      return false;
    }
    var fi = bufferedInfo();
    if (!fi || fi.ranges <= 0) {
      // 没有任何缓冲（新页面等首帧 / INIT 后首帧丢失 / 源端建屏中）：不能算源端静止，
      // 否则会静默等到天荒地老（R3-P1-1 复现场景）。
      return false;
    }
    if (fi.ranges > 1) {
      return false;
    }
    if (fi.end - video.currentTime > IDLE_LEAD_TOLERANCE) {
      return false;
    }
    return true;
  }

  /**
   * 首帧等待：本客户端还没有任何可播缓冲，且心跳正常。
   *
   * 新页面接管一个静止会话（全屏地图停稳）时，INIT 后可能迟迟没有首帧；这不是「源端静止」
   * （我们连一帧都没拿到），不能静默等待：宽限后周期请求关键帧，超时后自愈重连。
   */
  function firstFrameWaiting(t) {
    if (!wsOpen || !video || document.hidden) {
      return false;
    }
    var fi = bufferedInfo();
    if (fi && fi.ranges > 0) {
      return false;
    }
    return !!(lastPongAt && (t - lastPongAt) < HEARTBEAT_STALE_MS);
  }

  function statTick() {
    reportLag();
    var t = now();
    var dt = statStart ? (t - statStart) / 1000 : 1;
    if (dt <= 0) {
      dt = 1;
    }
    bitrate = statBytes * 8 / dt;
    statBytes = 0;
    statStart = t;

    var fc = totalFrames();
    if (fc >= 0) {
      if (lastFrameCount >= 0) {
        var f = (fc - lastFrameCount) / dt;
        if (f >= 0 && f < 240) {
          fpsValue = f;
        }
      }
      lastFrameCount = fc;
    }

    // 播放器可能因缓冲缺口暂停，静默尝试恢复
    if (!fatal && wsOpen && video.paused) {
      if (bufferedInfo()) {
        clog('paused', 'PAUSED ct=' + video.currentTime.toFixed(2) + ' rs=' + video.readyState);
        tryPlay();
      }
    }

    // 解码器丢帧（Chrome 的 getVideoPlaybackQuality；卡顿/解码跟不上时 droppedVideoFrames 会涨）
    try {
      var q = video.getVideoPlaybackQuality ? video.getVideoPlaybackQuality() : null;
      if (q) {
        droppedFrames = q.droppedVideoFrames || 0;
        totalVideoFrames = q.totalVideoFrames || 0;
      }
    } catch (e) {}

    // 卡顿检测与自愈（2026-12-15）：currentTime 一秒内前进不足 0.35s 记为卡住。
    // 旧逻辑「卡住就请求关键帧」是错的：纯数据迟到（无缺口）时不需要 IDR，反而制造大帧。
    // 现在：≥1.5s 先按状态自愈（缺口→跳缺口后关键帧；缓冲够但不走→重定位到最近关键帧；断供→请求 IDR）；
    //       ≥5s 仍卡住 → 重连 WS + 重建 MSE（限流 15s）。
    if (video && !fatal && wsOpen && !document.hidden && !video.paused) {
      var ct = video.currentTime;
      if (sourceIdle(t)) {
        // 源端静止：不算冻结，关闭进行中的冻结窗口（不计数、不触发自愈/重连），也不标断流。
        lastIdleAt = t;
        firstFrameWaitSince = 0;
        if (freezeStart) {
          freezeStart = 0;
          freezeRecoverTried = false;
        }
        lastTickCt = ct;
      } else if (firstFrameWaiting(t)) {
        // 首帧等待（心跳正常但没有可播缓冲）：不能静默当源端静止。宽限后周期请求关键帧，
        // 超过 FIRST_FRAME_RECONNECT_MS 仍无首帧则自愈重连（新连接会再次触发服务端 IDR 请求/地图刷帧）。
        if (!firstFrameWaitSince) {
          firstFrameWaitSince = t;
          clog('firstframe', 'WAIT first-frame');
        }
        lastIdleAt = 0;
        var waitFor = t - firstFrameWaitSince;
        if (waitFor >= FIRST_FRAME_WAIT_MS && (!lastKeyReqAt || t - lastKeyReqAt >= FIRST_FRAME_KEYREQ_GAP_MS)) {
          lastKeyReqAt = t;
          send({ t: 'keyframe' });
          clog('keyreq', 'KEYREQ firstframe waited=' + Math.round(waitFor) + 'ms');
        }
        if (waitFor >= FIRST_FRAME_RECONNECT_MS && t - lastRecoverReconnectAt >= RECOVER_RECONNECT_GAP_MS) {
          lastRecoverReconnectAt = t;
          clog('recover', 'RECOVER reconnect firstframe waited=' + Math.round(waitFor) + 'ms');
          reconnectNow();
        }
        if (freezeStart) {
          freezeStart = 0;
          freezeRecoverTried = false;
        }
        lastTickCt = ct;
      } else {
        firstFrameWaitSince = 0;
        if (lastTickCt >= 0) {
          if (ct - lastTickCt < 0.35) {
            if (!freezeStart) {
              freezeStart = t;
              freezeRecoverTried = false;
              var fi = bufferedInfo();
              clog('freeze', 'FREEZE ct=' + ct.toFixed(2) + ' rs=' + video.readyState +
                ' lead=' + (fi ? Math.round((fi.end - ct) * 1000) : -1) + 'ms br=' + (fi ? fi.ranges : 0) +
                ' pq=' + pendingSegments.length + ' sb=' + (sbUpdating ? 1 : 0) + ' df=' + droppedFrames);
            }
            var frozenFor = t - freezeStart;
            if (frozenFor >= FREEZE_RECOVER_MS && !freezeRecoverTried) {
              freezeRecoverTried = true;
              var ri = bufferedInfo();
              if (ri && ri.ranges > 1 && ct < ri.lastStart - 0.05) {
                var gt = firstKeyframeInRange(ri.lastStart, ri.end - 0.02);
                if (gt < 0 && !keyTimes.length) {
                  gt = ri.lastStart;
                }
                if (gt > 0) {
                  seekTo(gt, 'recover-gap');
                }
                clog('recover', 'RECOVER gap br=' + ri.ranges + ' ct=' + ct.toFixed(2) + ' target=' + gt.toFixed(2));
              } else if (ri && ri.end - ct > 0.4) {
                var kt = latestKeyframeAtOrBefore(ri.end - 0.02, ri.start + 0.05);
                if (kt > 0 && kt > ct + 0.05) {
                  seekTo(kt, 'recover-stall');
                  clog('recover', 'RECOVER stall lead=' + Math.round((ri.end - ct) * 1000) + 'ms target=' + kt.toFixed(2));
                } else {
                  recoverStall();
                  clog('recover', 'RECOVER replay lead=' + Math.round((ri.end - ct) * 1000) + 'ms');
                }
              }
              // 纯数据迟到不做任何请求：服务端切流/新客户端/INIT 变化时自己会请求 IDR（needsKeyframe），
              // 链路慢时请求 IDR 只会多出大关键帧；客户端只在 append 失败时请求（见 onAppendFailure）。
            }
            if (frozenFor >= FREEZE_RECONNECT_MS && t - lastRecoverReconnectAt >= RECOVER_RECONNECT_GAP_MS) {
              lastRecoverReconnectAt = t;
              clog('recover', 'RECOVER reconnect frozen=' + Math.round(frozenFor) + 'ms div=' +
                (lastFragAt ? Math.round(t - lastFragAt) : -1) + 'ms');
              reconnectNow();
            }
          } else if (freezeStart) {
            var dur = Math.round(t - freezeStart);
            // 只有持续 ≥ FREEZE_MS 才算一次「卡住」：单 tick 的缓冲边界抖动/源端停帧前的
            // 缓冲尾巴流逝（<1.5s）不计入，避免静止地图/设置页边界产生假 FREEZE。
            if (dur >= FREEZE_MS) {
              frozenMs += dur;
              freezeCount++;
              var rf = bufferedInfo();
              clog('resume', 'RESUME frozen=' + dur + 'ms ct=' + ct.toFixed(2) +
                ' lead=' + (rf ? Math.round((rf.end - ct) * 1000) : -1) + 'ms br=' + (rf ? rf.ranges : 0) +
                ' df=' + droppedFrames);
            }
            freezeStart = 0;
            freezeRecoverTried = false;
          }
        }
        lastTickCt = ct;
      }
    } else {
      lastTickCt = -1;
    }

    // HUD「网络」行：收流码率 + 是否断流（>FRAG_STALL_MS 没收到分片；源端静止不算断流）
    var divHud = lastFragAt ? Math.round(t - lastFragAt) : -1;
    netText = formatBitrate(bitrate) +
      (divHud > FRAG_STALL_MS && !sourceIdle(t) && !firstFrameWaiting(t) ? ' · 断流' : '');

    // 追平速率也在这里兜底：没有 append 时 manageBuffer 不会被调用，落后/恢复都要能生效。
    if (!fatal && wsOpen && video && !document.hidden) {
      var rateInfo = bufferedInfo();
      if (rateInfo && rateInfo.ranges === 1) {
        updateCatchupRate(rateInfo.end - video.currentTime);
      } else if (rateInfo && rateInfo.ranges > 1) {
        updateCatchupRate(0);
      }
    }

    updateHud();
  }

  /* ============================== 回传 ============================== */

  /**
   * 取 PIN：优先 URL 里的 `?pin=`（兼容旧书签），其次 sessionStorage。
   * 正常流程是用户在验证页输入 PIN，存到 sessionStorage，URL 保持干净。
   */
  function currentPin() {
    var m = /[?&]pin=(\d{4,12})/.exec(location.search || '');
    if (m) {
      return m[1];
    }
    try {
      return sessionStorage.getItem('webcast_pin') || '';
    } catch (e) {
      return '';
    }
  }

  function savePin(v) {
    try { sessionStorage.setItem('webcast_pin', v); } catch (e) {}
  }

  function clearPin() {
    try { sessionStorage.removeItem('webcast_pin'); } catch (e) {}
  }

  /**
   * 没有 PIN 时先要一次。
   *
   * 服务端在 WebSocket 升级阶段校验 PIN，所以这里只需要把页面重开成带 pin 的地址；
   * 不做任何前端"验证"（前端验证挡不住直接连 ws 的人）。
   */
  function requirePin() {
    if (currentPin()) {
      return true;
    }
    var layer = document.getElementById('pinLayer');
    var input = document.getElementById('pinInput');
    var go = document.getElementById('pinGo');
    if (!layer || !input) {
      return true; // 老页面/裁剪过的资产：不阻塞，交给服务端 403
    }
    showPinLayer('PIN 显示在手机 HyperCar 主界面的「浏览器接收端」卡片里');
    return false;
  }

  function showPinLayer(message) {
    var layer = document.getElementById('pinLayer');
    var input = document.getElementById('pinInput');
    var go = document.getElementById('pinGo');
    if (!layer || !input) {
      return;
    }
    var sub = document.querySelector('#pinLayer .pin-sub');
    if (sub && message) {
      sub.textContent = message;
    }
    // 验证页是全屏遮罩：把「连接中」提示、主页按钮、工具条、HUD 一起藏起来，
    // 否则半透明遮罩下会透出「连接中…」等字样（看起来像输入框里的占位符）。
    ['hint', 'float', 'hud', 'touch'].forEach(function (id) {
      var el = document.getElementById(id);
      if (el) {
        el.style.display = 'none';
      }
    });
    layer.style.display = 'flex';
    try { input.focus(); } catch (e) {}
    if (pinBound) {
      return;
    }
    pinBound = true;
    var submit = function () {
      var v = (input.value || '').replace(/[^0-9]/g, '');
      if (v.length < 4) {
        input.className = 'bad';
        return;
      }
      // 先问服务端对不对（/auth），错了立刻提示；对了就存下来并重新加载（URL 不带 pin）
      fetch('/auth?pin=' + encodeURIComponent(v), { cache: 'no-store' }).then(function (r) {
        if (r.ok) {
          savePin(v);
          location.reload();
        } else {
          input.className = 'bad';
          if (sub) { sub.textContent = 'PIN 不正确，请重试'; }
        }
      }).catch(function () {
        if (sub) { sub.textContent = '连不上服务，请确认手机上的浏览器投屏还在运行'; }
      });
    };
    if (go) { go.addEventListener('click', submit, false); }
    input.addEventListener('keydown', function (e) {
      if (e.key === 'Enter' || e.keyCode === 13) { e.preventDefault(); submit(); }
    }, false);
  }

  function send(obj) {
    if (!ws || ws.readyState !== 1) {
      return;
    }
    try {
      ws.send(JSON.stringify(obj));
    } catch (e) {
      /* ignore */
    }
  }

  function sendTouch(action, x, y, id) {
    send({ t: 'touch', a: action, x: round4(x), y: round4(y), id: id });
  }

  function sendKey(k) {
    send({ t: 'key', k: k });
  }

  /**
   * 上报的「编码画布尺寸」= **屏幕物理尺寸**，而不是浏览器可视区域。
   *
   * 为什么：进/出全屏只改变浏览器可视区域，屏幕尺寸不变。按屏幕定画布之后，
   * 进出全屏**不需要重建编码器**，也就没有那一秒的闪屏；代价是窗口模式下画面
   * 会按屏幕比例留黑边（触控映射 `normPoint` 已经按视频比例算黑边，不受影响）。
   *
   * 用 CSS 像素 × devicePixelRatio 得到物理像素，再交给服务端限到 1920×1080。
   */
  function screenW() {
    var dpr = window.devicePixelRatio || 1;
    var w = (window.screen && window.screen.width) || 0;
    if (w > 0) {
      return Math.round(w * dpr);
    }
    return window.innerWidth || document.documentElement.clientWidth || 0;
  }

  function screenH() {
    var dpr = window.devicePixelRatio || 1;
    var h = (window.screen && window.screen.height) || 0;
    if (h > 0) {
      return Math.round(h * dpr);
    }
    return window.innerHeight || document.documentElement.clientHeight || 0;
  }

  /* ============================== WebSocket ============================== */

  function wsUrl() {
    var proto = location.protocol === 'https:' ? 'wss://' : 'ws://';
    // PIN 走 query：服务端在 WebSocket 升级时校验，静态页面本身不设限。
    var pin = currentPin();
    return proto + location.host + '/ws' + (pin ? '?pin=' + pin : '');
  }

  function connect() {
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    if (ws) {
      try {
        ws.onopen = null;
        ws.onmessage = null;
        ws.onerror = null;
        ws.onclose = null;
        ws.close();
      } catch (e) {
        /* ignore */
      }
      ws = null;
    }
    wsOpen = false;

    if (!window.WebSocket) {
      showFatal('此浏览器不支持 WebSocket', '请安装 Chrome 后重试');
      return;
    }

    setStatus('连接中');

    var socket = null;
    try {
      socket = new WebSocket(wsUrl());
    } catch (e2) {
      setStatus('重连中');
      scheduleReconnect();
      return;
    }
    ws = socket;

    try {
      socket.binaryType = 'arraybuffer';
    } catch (e3) {
      /* ignore */
    }

    socket.onopen = function () {
      if (socket !== ws) {
        return;
      }
      wsOpen = true;
      everConnected = true;
      failedConnects = 0;
      initData = null;
      statBytes = 0;
      statStart = now();
      recvWinBytes = 0;
      recvWinFrags = 0;
      recvWinStart = now();
      lastFragAt = 0;
      lastPongAt = now();
      lastIdleAt = 0;
      firstFrameWaitSince = 0;
      rtt = -1;
      // 新连接：旧 MSE/时间轴作废，等 INIT 重建；关键帧位置与自愈状态一并复位
      keyTimes = [];
      pendingSegments = [];
      justAppended = null;
      freezeStart = 0;
      freezeRecoverTried = false;
      lastTickCt = -1;
      rvcLastAt = 0;
      rvcMaxGap = 0;
      rvcStalls = 0;
      rvcWinFrames = 0;
      reconnectDelay = RECONNECT_BASE;
      clog('wsopen', 'WS open');
      if (!fatal) {
        setStatus('已连接');
        showHint('已连接', '等待视频数据…');
      }
      showHud();
      tryPlay();
      send({ t: 'hello', w: screenW(), h: screenH() });
      startPing();
    };

    socket.onmessage = function (ev) {
      if (socket !== ws) {
        return;
      }
      onWsMessage(ev);
    };

    socket.onerror = function () {
      // onclose 会紧随其后，这里不做事
    };

    socket.onclose = function () {
      if (socket !== ws) {
        return;
      }
      onSocketClosed();
    };
  }

  function onSocketClosed() {
    wsOpen = false;
    ws = null;
    stopPing();
    if (!fatal) {
      setStatus('重连中');
      showHint('重连中…', '正在重新连接车机');
    }
    showHud();
    scheduleReconnect();
  }

  var failedConnects = 0;
  var everConnected = false;
  var pinBound = false;

  var reconnectDelay = RECONNECT_BASE;

  function scheduleReconnect() {
    if (fatal || reconnectTimer) {
      return;
    }
    // 连续多次连不上、且一次都没成功过 —— 大概率是 PIN 失效（手机重启服务会换 PIN）。
    failedConnects++;
    if (!everConnected && failedConnects >= 3) {
      clearPin();
      failedConnects = 0;
      showPinLayer('PIN 可能已失效，请重新输入');
      return;
    }
    var delay = reconnectDelay;
    reconnectDelay = Math.min(RECONNECT_MAX, Math.max(RECONNECT_BASE, reconnectDelay * 2));
    reconnectTimer = setTimeout(function () {
      reconnectTimer = null;
      connect();
    }, delay);
  }

  // 自愈重连：卡住超过 FREEZE_RECONNECT_MS 时调用，放弃旧 WS/MSE，重新走一遍连接与 INIT
  function reconnectNow() {
    if (fatal) {
      return;
    }
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
    var old = ws;
    ws = null;
    wsOpen = false;
    stopPing();
    if (old) {
      try {
        old.onopen = null;
        old.onmessage = null;
        old.onerror = null;
        old.onclose = null;
        old.close();
      } catch (e) {
        /* ignore */
      }
    }
    reconnectDelay = RECONNECT_BASE;
    connect();
  }

  /** 浏览器端事件日志：经 WS 回传，手机日志里显示为 `WEBCAST-CLIENT: ...`（同类事件 1s 限流）。 */
  function clog(key, msg) {
    var t = now();
    if (lastEvtLogAt[key] && t - lastEvtLogAt[key] < 1000) {
      return;
    }
    lastEvtLogAt[key] = t;
    if (wsOpen) {
      send({ t: 'log', m: String(msg).slice(0, 180) });
    }
  }

  /**
   * 浏览器端诊断：每 DIAG_INTERVAL 上报一次状态，配合手机侧的发送统计定位卡顿。
   * 关键字段：lean=视频缓冲领先(ms)、alen=音频领先、br=buffered 段数（>1 说明中间缺片）、
   * df=解码器丢帧、fr/fms=卡顿次数/累计时长、div=距上次收到分片(ms)、recv=收流 kbps、wsb=WS 待发字节。
   */
  function reportDiag() {
    if (!wsOpen || fatal) {
      return;
    }
    var t = now();
    var info = bufferedInfo();
    var ct = video ? video.currentTime : 0;
    var lead = info ? Math.max(0, Math.round((info.end - ct) * 1000)) : -1;
    var aLead = 0;
    if (audioCtx && audioQueueTime > audioCtx.currentTime) {
      aLead = Math.round((audioQueueTime - audioCtx.currentTime) * 1000);
    }
    var dtSec = recvWinStart ? Math.max(0.05, (t - recvWinStart) / 1000) : 1;
    recvKbps = Math.round(recvWinBytes * 8 / dtSec / 1000);
    var msg = {
      t: 'diag',
      r: Math.round(t / 1000),
      ct: +ct.toFixed(2),
      rs: video ? video.readyState : -1,
      p: video && video.paused ? 1 : 0,
      lean: lead,
      alen: aLead,
      bs: info ? +info.start.toFixed(2) : 0,
      be: info ? +info.end.toFixed(2) : 0,
      br: info ? info.ranges : 0,
      fps: fpsValue >= 0 ? +fpsValue.toFixed(1) : -1,
      df: droppedFrames,
      tf: totalVideoFrames,
      sb: sbUpdating ? 1 : 0,
      pq: pendingSegments.length,
      qf: quotaFails,
      seek: seekCount,
      fr: freezeCount,
      fms: frozenMs,
      fz: freezeStart ? 1 : 0,
      div: lastFragAt ? Math.round(t - lastFragAt) : -1,
      frag: recvWinFrags,
      recv: recvKbps,
      wsb: ws && typeof ws.bufferedAmount === 'number' ? Math.round(ws.bufferedAmount) : 0,
      hid: document.hidden ? 1 : 0,
      aud: audioLabel || String(audioCodec),
      rvf: rvcWinFrames,
      rvmax: Math.round(rvcMaxGap),
      rvs: rvcStalls,
      kt: keyTimes.length,
      idle: sourceIdle(t) ? 1 : 0,
      wf: firstFrameWaiting(t) ? 1 : 0,
      rate: video ? Math.round((video.playbackRate || 1) * 100) / 100 : 1,
      ad: audioDropped,
      au: audioUnderruns
    };
    send(msg);
    if (lastFragAt && t - lastFragAt > FRAG_STALL_MS && !sourceIdle(t) && !firstFrameWaiting(t) &&
        (!lastNoFragLogAt || t - lastNoFragLogAt > 2000)) {
      lastNoFragLogAt = t;
      send({ t: 'log', m: 'NOFRAG div=' + Math.round(t - lastFragAt) + 'ms pq=' + pendingSegments.length + ' ct=' + ct.toFixed(2) });
    }
    recvWinFrags = 0;
    recvWinBytes = 0;
    recvWinStart = t;
    rvcWinFrames = 0;
    rvcMaxGap = 0;
    rvcStalls = 0;
  }

  /** 上报「画面缓冲领先量」：服务端据此做自适应码率（延迟优先，降码率换流畅）。 */
  function reportLag() {
    if (!wsOpen || !video) {
      return;
    }
    var ahead = 0;
    try {
      var b = video.buffered;
      if (b && b.length > 0) {
        ahead = Math.max(0, b.end(b.length - 1) - video.currentTime);
      }
    } catch (e) {}
    if (audioCtx && audioQueueTime > audioCtx.currentTime) {
      ahead = Math.max(ahead, audioQueueTime - audioCtx.currentTime);
    }
    var ms = Math.round(ahead * 1000);
    if (ms >= 0 && ms < 60000) {
      send({ t: 'lag', ms: ms });
    }
  }

  function startPing() {
    stopPing();
    pingTimer = setInterval(function () {
      if (wsOpen) {
        send({ t: 'ping', ts: now() });
      }
    }, PING_INTERVAL);
  }

  function stopPing() {
    if (pingTimer) {
      clearInterval(pingTimer);
      pingTimer = null;
    }
  }

  function onWsMessage(ev) {
    var data = ev.data;
    if (!data) {
      return;
    }
    if (typeof data === 'string') {
      onWsText(data);
      return;
    }
    if (data instanceof ArrayBuffer) {
      onFrameBuffer(data);
      return;
    }
    if (window.Blob && data instanceof Blob) {
      var reader = new FileReader();
      reader.onload = function () {
        if (reader.result) {
          onFrameBuffer(reader.result);
        }
      };
      try {
        reader.readAsArrayBuffer(data);
      } catch (e) {
        /* ignore */
      }
      return;
    }
    // 某些环境直接给 TypedArray
    if (data.buffer && data.byteLength !== undefined) {
      onFrameBuffer(data.buffer);
    }
  }

  function onWsText(text) {
    var msg = null;
    try {
      msg = JSON.parse(text);
    } catch (e) {
      return;
    }
    if (!msg || typeof msg !== 'object') {
      return;
    }
    if (msg.t === 'pong') {
      lastPongAt = now();
      var ts = msg.ts;
      if (typeof ts === 'number' && ts > 0) {
        var r = now() - ts;
        // 只接受合理范围，防止时钟漂移导致的怪异数值
        if (r >= 0 && r < 60000) {
          rtt = r;
        }
      }
      return;
    }
    // 服务端把失败原因直接推过来：显示在提示层，别让用户对着黑屏猜
    if (msg.t === 'error') {
      fatal = true;
      showFatal('投屏失败', String(msg.m || '未知原因'));
      return;
    }
    // 单客户端策略：新窗口接管时，旧页面要说明自己已经不在用了
    if (msg.t === 'replaced') {
      fatal = true;
      showFatal('已在别处打开', String(msg.m || '这个页面已被新的浏览器窗口接管'));
    }
    // 当前音频编码（自动/无损/省流模式下会变），显示在 HUD 的「音频」行
    if (msg.t === 'audio') {
      audioLabel = String(msg.label || '');
      var audEl = document.getElementById('aud');
      if (audEl) {
        audEl.textContent = audioLabel || '--';
      }
    }
  }

  /* ============================== 触摸 / 鼠标 ============================== */

  // 把客户端坐标换算成视频画面内的归一化坐标（考虑 object-fit: contain 的黑边）
  function normPoint(cx, cy) {
    var rect = touchEl.getBoundingClientRect();
    var w = rect.width || touchEl.clientWidth || 1;
    var h = rect.height || touchEl.clientHeight || 1;
    var x = (cx - rect.left) / w;
    var y = (cy - rect.top) / h;

    var vw = video.videoWidth || 0;
    var vh = video.videoHeight || 0;
    if (vw > 0 && vh > 0) {
      var scale = Math.min(w / vw, h / vh);
      var dw = vw * scale;
      var dh = vh * scale;
      if (dw > 0 && dh > 0) {
        x = (cx - rect.left - (w - dw) / 2) / dw;
        y = (cy - rect.top - (h - dh) / 2) / dh;
      }
    }
    return { x: clamp01(x), y: clamp01(y) };
  }

  function queueMove(slot, p) {
    pendingMove[slot] = p;
    var t = now();
    var wait = MOVE_THROTTLE - (t - lastMoveAt[slot]);
    if (wait <= 0) {
      flushMove(slot);
      return;
    }
    if (!moveTimer[slot]) {
      moveTimer[slot] = setTimeout(function () {
        moveTimer[slot] = null;
        flushMove(slot);
      }, wait);
    }
  }

  function flushMove(slot) {
    var p = pendingMove[slot];
    if (!p) {
      return;
    }
    pendingMove[slot] = null;
    lastMoveAt[slot] = now();
    sendTouch('move', p.x, p.y, slot);
  }

  function clearMoveTimer(slot) {
    pendingMove[slot] = null;
    if (moveTimer[slot]) {
      clearTimeout(moveTimer[slot]);
      moveTimer[slot] = null;
    }
  }

  function onTouchStart(e) {
    e.preventDefault();
    tryPlay();
    resumeAudio();
    var list = e.changedTouches;
    if (!list) {
      return;
    }
    for (var i = 0; i < list.length; i++) {
      var t = list[i];
      if (slotFor[t.identifier] !== undefined) {
        continue;
      }
      var slot = -1;
      var k;
      for (k = 0; k < 2; k++) {
        if (!slotUsed[k]) {
          slot = k;
          break;
        }
      }
      if (slot < 0) {
        continue; // 超过两指，忽略
      }
      slotUsed[slot] = true;
      slotFor[t.identifier] = slot;
      var p = normPoint(t.clientX, t.clientY);
      slotPoint[slot] = p;
      lastMoveAt[slot] = 0;
      sendTouch('down', p.x, p.y, slot);
    }
  }

  function onTouchMove(e) {
    e.preventDefault();
    var list = e.changedTouches;
    if (!list) {
      return;
    }
    for (var i = 0; i < list.length; i++) {
      var t = list[i];
      var slot = slotFor[t.identifier];
      if (slot === undefined) {
        continue;
      }
      var p = normPoint(t.clientX, t.clientY);
      slotPoint[slot] = p;
      queueMove(slot, p);
    }
  }

  function onTouchEnd(e) {
    e.preventDefault();
    var list = e.changedTouches;
    if (!list) {
      return;
    }
    for (var i = 0; i < list.length; i++) {
      var t = list[i];
      var slot = slotFor[t.identifier];
      if (slot === undefined) {
        continue;
      }
      var p = slotPoint[slot] || normPoint(t.clientX, t.clientY);
      clearMoveTimer(slot);
      delete slotFor[t.identifier];
      slotUsed[slot] = false;
      slotPoint[slot] = null;
      sendTouch('up', p.x, p.y, slot);
    }
  }

  function onMouseDown(e) {
    if (e.button === 2) {
      // 右键 = 返回
      e.preventDefault();
      sendKey('back');
      return;
    }
    if (e.button !== 0) {
      return;
    }
    e.preventDefault();
    tryPlay();
    resumeAudio();
    mouseDown = true;
    var p = normPoint(e.clientX, e.clientY);
    slotPoint[0] = p;
    sendTouch('down', p.x, p.y, 0);
  }

  function onMouseMove(e) {
    if (!mouseDown) {
      return;
    }
    var p = normPoint(e.clientX, e.clientY);
    slotPoint[0] = p;
    queueMove(0, p);
  }

  function onMouseUp(e) {
    if (!mouseDown) {
      return;
    }
    mouseDown = false;
    clearMoveTimer(0);
    var p = slotPoint[0] || normPoint(e.clientX, e.clientY);
    slotPoint[0] = null;
    sendTouch('up', p.x, p.y, 0);
  }

  function onKeyDown(e) {
    var key = e.key || '';
    var code = e.keyCode || e.which || 0;
    if (key === 'Escape' || key === 'Esc' || code === 27) {
      e.preventDefault();
      sendKey('back');
      return;
    }
    // 方向键 / 回车当成车机的旋钮与确认键（全屏地图里的选择、列表导航都靠它）
    if (key === 'ArrowUp' || code === 38) { e.preventDefault(); sendKey('up'); return; }
    if (key === 'ArrowDown' || code === 40) { e.preventDefault(); sendKey('down'); return; }
    if (key === 'ArrowLeft' || code === 37) { e.preventDefault(); sendKey('left'); return; }
    if (key === 'ArrowRight' || code === 39) { e.preventDefault(); sendKey('right'); return; }
    if (key === 'Enter' || code === 13) { e.preventDefault(); sendKey('select'); return; }
  }

  function preventDefaultHandler(e) {
    e.preventDefault();
  }

  /* ============================== 事件绑定 / 启动 ============================== */

  function bindVideoEvents() {
    video.addEventListener('loadedmetadata', function () {
      hideHint();
      updateHud();
    }, false);

    video.addEventListener('playing', function () {
      if (!fatal) {
        hideHint();
        if (wsOpen) {
          setStatus('已连接');
        }
      }
    }, false);

    video.addEventListener('waiting', function () {
      clog('waiting', 'EV waiting ct=' + video.currentTime.toFixed(2) + ' rs=' + video.readyState);
    }, false);

    video.addEventListener('stalled', function () {
      clog('stalled', 'EV stalled ct=' + video.currentTime.toFixed(2) + ' rs=' + video.readyState);
      tryPlay();
    }, false);

    video.addEventListener('emptied', function () {
      clog('emptied', 'EV emptied');
    }, false);

    video.addEventListener('error', function () {
      // 真实错误由 appendBuffer / SourceBuffer error 处理，这里仅尝试保持播放
      clog('verror', 'EV error code=' + (video.error ? video.error.code : -1));
      tryPlay();
    }, false);
  }

  /** 常驻「主页」按钮：回到自绘车机首页（全屏地图 → 退出地图；其它页面 → 返回上一级）。 */
  function bindHomeButton() {
    var btn = document.getElementById('back');
    if (!btn) {
      return;
    }
    var onPress = function (e) {
      e.preventDefault();
      e.stopPropagation();
      tryPlay();
      sendKey('home');
    };
    btn.addEventListener('touchstart', onPress, false);
    btn.addEventListener('mousedown', onPress, false);
  }

  function bindInput() {
    var hasTouch = ('ontouchstart' in window) || (navigator.maxTouchPoints > 0);

    // 主页按钮必须在触屏/鼠标两种设备上都绑定：
    // 之前它被错放在「非触屏」的 else 分支里，车机（触屏）上点它没反应，
    // 全屏地图又裁掉了高德自己的按钮，用户就彻底出不来了。
    bindHomeButton();

    // 点画面（触摸层）时把工具条收起来，避免挡界面
    var collapseOnCanvas = function () {
      if (floatExpanded) {
        setFloatExpanded(false);
      }
    };
    if (window.PointerEvent) {
      touchEl.addEventListener('pointerdown', collapseOnCanvas, true);
    } else {
      touchEl.addEventListener('touchstart', collapseOnCanvas, true);
      touchEl.addEventListener('mousedown', collapseOnCanvas, true);
    }

    if (hasTouch) {
      touchEl.addEventListener('touchstart', onTouchStart, false);
      touchEl.addEventListener('touchmove', onTouchMove, false);
      touchEl.addEventListener('touchend', onTouchEnd, false);
      touchEl.addEventListener('touchcancel', onTouchEnd, false);
    } else {
      touchEl.addEventListener('mousedown', onMouseDown, false);
      touchEl.addEventListener('mousemove', onMouseMove, false);
      window.addEventListener('mouseup', onMouseUp, false);
    }

    // 禁止长按菜单 / 双击缩放 / 页面缩放
    touchEl.addEventListener('contextmenu', preventDefaultHandler, false);
    touchEl.addEventListener('dblclick', preventDefaultHandler, false);
    document.addEventListener('contextmenu', preventDefaultHandler, false);
    document.addEventListener('keydown', onKeyDown, false);
  }

  function bindTools() {
    function bind(el, action) {
      if (!el) {
        return;
      }
      var press = function (e) {
        e.preventDefault();
        e.stopPropagation();
        action();
      };
      // 触屏与鼠标都绑：车机上只有 touchstart 可靠（部分浏览器 touch-action:none 后不补 click）
      el.addEventListener('touchstart', press, false);
      el.addEventListener('mousedown', press, false);
    }
    bind(document.getElementById('btnFull'), toggleFullscreen);
    bind(document.getElementById('btnMute'), function () { tryPlay(); toggleMute(); });
    bind(document.getElementById('btnDebug'), function () { setDebugHud(!debugHud); });
  }

  /* ============================== 悬浮工具条 ============================== */
  // 主页 / 全屏 / 声音 / 调试 收在一个可拖动的小圆钮里（#float）。
  // 收起时只占 44px，不挡画面；点一下展开，按住拖动，松手后记住位置；
  // 8 秒无操作、或点一下画面（#touch）自动收起。
  var floatEl = null;
  var floatHandle = null;
  var floatPanel = null;
  var floatExpanded = false;
  var floatNorm = null;
  var floatHideTimer = null;

  function floatHandleSize() {
    var r = floatHandle && floatHandle.getBoundingClientRect ? floatHandle.getBoundingClientRect() : null;
    return (r && r.width) ? r.width : 44;
  }

  function clampFloat(left, top) {
    var size = floatHandleSize();
    var w = window.innerWidth || document.documentElement.clientWidth || 1280;
    var h = window.innerHeight || document.documentElement.clientHeight || 720;
    var maxX = Math.max(FLOAT_MARGIN, w - size - FLOAT_MARGIN);
    var maxY = Math.max(FLOAT_MARGIN, h - size - FLOAT_MARGIN);
    return { x: Math.min(Math.max(left, FLOAT_MARGIN), maxX), y: Math.min(Math.max(top, FLOAT_MARGIN), maxY), w: w };
  }

  function applyFloat(left, top) {
    if (!floatEl) {
      return;
    }
    var p = clampFloat(left, top);
    floatEl.style.left = Math.round(p.x) + 'px';
    floatEl.style.top = Math.round(p.y) + 'px';
    // 手柄在屏幕右半边时面板向左展开，避免溢出屏幕（左半边则向右展开）
    floatEl.className = floatEl.className.replace(/\s*left/g, '') + (p.x + floatHandleSize() / 2 > p.w / 2 ? ' left' : '');
  }

  function saveFloatPos() {
    if (!floatEl) {
      return;
    }
    var w = window.innerWidth || 1280;
    var h = window.innerHeight || 720;
    floatNorm = {
      fx: w > 0 ? (parseFloat(floatEl.style.left) || 0) / w : 1,
      fy: h > 0 ? (parseFloat(floatEl.style.top) || 0) / h : 0
    };
    try {
      localStorage.setItem(FLOAT_STORE, JSON.stringify(floatNorm));
    } catch (e) {}
  }

  function restoreFloatPos() {
    if (!floatEl) {
      return;
    }
    var w = window.innerWidth || document.documentElement.clientWidth || 1280;
    var h = window.innerHeight || document.documentElement.clientHeight || 720;
    if (!floatNorm) {
      floatNorm = { fx: 1, fy: 0 }; // 默认：右上角
      try {
        var saved = localStorage.getItem(FLOAT_STORE);
        if (saved) {
          var o = JSON.parse(saved);
          if (o && isFinite(o.fx) && isFinite(o.fy)) {
            floatNorm = { fx: +o.fx, fy: +o.fy };
          }
        }
      } catch (e) {}
    }
    applyFloat(floatNorm.fx * w, floatNorm.fy * h);
  }

  function setFloatExpanded(on) {
    if (!floatEl) {
      return;
    }
    floatExpanded = !!on;
    if (floatHideTimer) {
      clearTimeout(floatHideTimer);
      floatHideTimer = null;
    }
    floatEl.className = floatEl.className.replace(/\s*expanded/g, '') + (floatExpanded ? ' expanded' : '');
    if (floatExpanded) {
      scheduleFloatCollapse(FLOAT_COLLAPSE_MS);
    }
  }

  function scheduleFloatCollapse(ms) {
    if (floatHideTimer) {
      clearTimeout(floatHideTimer);
      floatHideTimer = null;
    }
    if (!floatExpanded) {
      return;
    }
    floatHideTimer = setTimeout(function () {
      floatHideTimer = null;
      setFloatExpanded(false);
    }, typeof ms === 'number' ? ms : FLOAT_COLLAPSE_MS);
  }

  function bindFloat() {
    floatEl = document.getElementById('float');
    floatHandle = document.getElementById('floatHandle');
    floatPanel = document.getElementById('floatPanel');
    if (!floatEl || !floatHandle || !floatPanel) {
      return;
    }
    restoreFloatPos();
    setFloatExpanded(false);

    // 按住手柄拖动；没移动就松开 = 展开/收起。
    var drag = null;

    function startDrag(x, y, id) {
      var rect = floatHandle.getBoundingClientRect();
      drag = { id: id, sx: x, sy: y, left: rect.left, top: rect.top, moved: false };
      floatEl.className += ' dragging';
      if (floatHideTimer) {
        clearTimeout(floatHideTimer);
        floatHideTimer = null;
      }
    }

    function moveDrag(x, y) {
      if (!drag) {
        return;
      }
      var dx = x - drag.sx;
      var dy = y - drag.sy;
      if (!drag.moved && Math.abs(dx) + Math.abs(dy) < FLOAT_DRAG_SLOP) {
        return;
      }
      drag.moved = true;
      applyFloat(drag.left + dx, drag.top + dy);
    }

    function endDrag() {
      if (!drag) {
        return;
      }
      var moved = drag.moved;
      drag = null;
      floatEl.className = floatEl.className.replace(/\s*dragging/g, '');
      if (moved) {
        saveFloatPos();
        if (floatExpanded) {
          scheduleFloatCollapse(FLOAT_COLLAPSE_MS);
        }
      } else {
        // 点击手柄 = 展开 / 收起
        setFloatExpanded(!floatExpanded);
      }
    }

    if (window.PointerEvent) {
      floatHandle.addEventListener('pointerdown', function (e) {
        if (e.pointerType === 'mouse' && e.button !== 0) {
          return;
        }
        e.preventDefault();
        e.stopPropagation();
        try { floatHandle.setPointerCapture(e.pointerId); } catch (err) {}
        startDrag(e.clientX, e.clientY, e.pointerId);
      }, false);
      floatHandle.addEventListener('pointermove', function (e) {
        if (drag && e.pointerId === drag.id) {
          e.preventDefault();
          moveDrag(e.clientX, e.clientY);
        }
      }, false);
      var finishPointer = function (e) {
        if (drag && e.pointerId === drag.id) {
          e.preventDefault();
          endDrag();
        }
      };
      floatHandle.addEventListener('pointerup', finishPointer, false);
      floatHandle.addEventListener('pointercancel', finishPointer, false);
      // 按住面板时重置计时；松手后 350ms 收起（让按钮反馈一下再收）
      floatPanel.addEventListener('pointerdown', function () {
        scheduleFloatCollapse(FLOAT_COLLAPSE_MS);
      }, true);
      var panelUp = function () {
        if (floatExpanded) {
          scheduleFloatCollapse(350);
        }
      };
      floatPanel.addEventListener('pointerup', panelUp, true);
      floatPanel.addEventListener('pointercancel', panelUp, true);
    } else {
      // 老浏览器兜底：touch + mouse
      floatHandle.addEventListener('touchstart', function (e) {
        e.preventDefault();
        e.stopPropagation();
        var t = e.changedTouches && e.changedTouches[0];
        if (t) {
          startDrag(t.clientX, t.clientY, t.identifier);
        }
      }, false);
      floatHandle.addEventListener('touchmove', function (e) {
        e.preventDefault();
        var t = e.changedTouches && e.changedTouches[0];
        if (t && drag && t.identifier === drag.id) {
          moveDrag(t.clientX, t.clientY);
        }
      }, false);
      var touchEnd = function (e) {
        var t = e.changedTouches && e.changedTouches[0];
        if (t && drag && t.identifier === drag.id) {
          endDrag();
        }
      };
      floatHandle.addEventListener('touchend', touchEnd, false);
      floatHandle.addEventListener('touchcancel', touchEnd, false);
      floatHandle.addEventListener('mousedown', function (e) {
        if (e.button !== 0) {
          return;
        }
        e.preventDefault();
        e.stopPropagation();
        startDrag(e.clientX, e.clientY, -1);
        var mv = function (ev) { moveDrag(ev.clientX, ev.clientY); };
        var up = function () {
          window.removeEventListener('mousemove', mv, false);
          window.removeEventListener('mouseup', up, false);
          endDrag();
        };
        window.addEventListener('mousemove', mv, false);
        window.addEventListener('mouseup', up, false);
      }, false);
      floatPanel.addEventListener('touchstart', function () {
        scheduleFloatCollapse(FLOAT_COLLAPSE_MS);
      }, true);
      var panelUpTouch = function () {
        if (floatExpanded) {
          scheduleFloatCollapse(350);
        }
      };
      floatPanel.addEventListener('touchend', panelUpTouch, true);
      floatPanel.addEventListener('mouseup', panelUpTouch, true);
    }

    // 视口变化（进出全屏 / 旋转）后把悬浮钮夹回屏幕内
    window.addEventListener('resize', restoreFloatPos, false);
    window.addEventListener('orientationchange', function () {
      setTimeout(restoreFloatPos, 250);
    }, false);
  }

  function bindHud() {
    hud.addEventListener('click', function (e) {
      e.preventDefault();
      e.stopPropagation();
      fadeHud();
    }, false);
  }

  var viewportTimer = null;

  /** 视口变了（进/出全屏、拖窗口）→ 重发 hello，服务端按新尺寸重建编码画布。 */
  function onViewportChanged() {
    if (!wsOpen) {
      return;
    }
    if (viewportTimer) {
      clearTimeout(viewportTimer);
    }
    viewportTimer = setTimeout(function () {
      viewportTimer = null;
      if (wsOpen && !fatal) {
        send({ t: 'hello', w: screenW(), h: screenH() });
      }
    }, 300);
  }

  function bindLifecycle() {
    // 只关心「屏幕尺寸」变化（旋转/分辨率变化）。进出全屏不改变屏幕尺寸 →
    // 重发的 hello 数值不变 → 服务端不会重建画面源（这正是避免闪屏的关键）。
    window.addEventListener('resize', onViewportChanged, false);
    window.addEventListener('orientationchange', onViewportChanged, false);
    document.addEventListener('visibilitychange', function () {
      clog('vis', 'VIS hidden=' + (document.hidden ? 1 : 0));
      if (document.hidden) {
        return;
      }
      // 回前台：rVFC 间隔会跨过隐藏期，不做重置会被误判成帧停顿；心跳/静止判定也重新起算
      rvcLastAt = 0;
      lastTickCt = -1;
      lastIdleAt = 0;
      firstFrameWaitSince = 0;
      lastPongAt = now();
      freezeStart = 0;
      freezeRecoverTried = false;
      tryPlay();
      if (!fatal && !ws) {
        scheduleReconnect();
      } else if (!fatal && wsOpen && video && video.paused) {
        manageBuffer();
      }
    }, false);
  }

  function boot() {
    if (!getMediaSourceCtor()) {
      showFatal('此浏览器不支持 MSE，请安装 Chrome');
    }

    bindVideoEvents();
    bindInput();
    bindTools();
    bindFloat();
    bindHud();
    bindLifecycle();

    // 没有 PIN 就先要 PIN（重开成 /?pin=xxxx 再连）。有 PIN 才继续初始化。
    if (!requirePin()) {
      return;
    }

    showHud();
    statStart = now();
    initFrameCounter();
    statTimer = setInterval(statTick, 1000);
    diagTimer = setInterval(reportDiag, DIAG_INTERVAL);

    connect();
  }

  // QA/诊断用的只读探针：自动化测试和"为什么没声音"的现场排查都靠它。
  window.__webcastStats = function () {
    return {
      videoWidth: video ? video.videoWidth : 0,
      videoHeight: video ? video.videoHeight : 0,
      currentTime: video ? +video.currentTime.toFixed(2) : 0,
      readyState: video ? video.readyState : -1,
      error: video && video.error ? video.error.code : null,
      audioCodec: audioCodec,
      audioRate: audioRate,
      audioChannels: audioChannels,
      audioPending: audioPending,
      audioDropped: audioDropped,
      audioUnderruns: audioUnderruns,
      audioQueueLeadMs: (audioCtx && audioQueueTime > audioCtx.currentTime) ? Math.round((audioQueueTime - audioCtx.currentTime) * 1000) : 0,
      audioLabel: audioLabel,
      audioCtxState: audioCtx ? audioCtx.state : 'none',
      audioMuted: audioMuted,
      debugHud: debugHud,
      floatExpanded: floatExpanded,
      floatX: floatEl ? Math.round(parseFloat(floatEl.style.left) || 0) : 0,
      floatY: floatEl ? Math.round(parseFloat(floatEl.style.top) || 0) : 0,
      bufferedLeadMs: (function () { var i = bufferedInfo(); return i ? Math.max(0, Math.round((i.end - video.currentTime) * 1000)) : 0; })(),
      bufferedRanges: (function () { var i = bufferedInfo(); return i ? i.ranges : 0; })(),
      droppedFrames: droppedFrames,
      totalVideoFrames: totalVideoFrames,
      freezeCount: freezeCount,
      frozenMs: frozenMs,
      fragmentGapMs: lastFragAt ? Math.round(now() - lastFragAt) : -1,
      keyframeCount: keyTimes.length,
      rvcMaxGapMs: Math.round(rvcMaxGap),
      rvcStalls: rvcStalls,
      sourceIdle: sourceIdle(now()) ? 1 : 0,
      firstFrameWaiting: firstFrameWaiting(now()) ? 1 : 0,
      playbackRate: video ? Math.round((video.playbackRate || 1) * 100) / 100 : 1,
      firstFrameWaitMs: firstFrameWaitSince ? Math.round(now() - firstFrameWaitSince) : 0,
      heartbeatAgeMs: lastPongAt ? Math.round(now() - lastPongAt) : -1,
      netText: netText,
      recvKbps: recvKbps,
      pendingSegments: pendingSegments.length,
      seekCount: seekCount,
      wsBuffered: ws && typeof ws.bufferedAmount === 'number' ? ws.bufferedAmount : 0,
      fullscreen: !!(document.fullscreenElement || document.webkitFullscreenElement),
      screenW: screenW(),
      screenH: screenH(),
      innerW: window.innerWidth,
      innerH: window.innerHeight,
      audioNodes: audioNodes.length,
      audioQueueTime: +audioQueueTime.toFixed(2),
      audioCtxTime: audioCtx ? +audioCtx.currentTime.toFixed(2) : 0,
      wsOpen: !!wsOpen,
      pin: currentPin() ? 'set' : 'missing'
    };
  };

  // 悬浮工具条的自动化/诊断钩子（与 __webcastStats 一样只做读写，不改变业务流程）
  window.__webcastFloat = {
    expand: function () { setFloatExpanded(true); },
    collapse: function () { setFloatExpanded(false); },
    isExpanded: function () { return floatExpanded; },
    reset: function () {
      try { localStorage.removeItem(FLOAT_STORE); } catch (e) {}
      floatNorm = null;
      restoreFloatPos();
    }
  };

  boot();
}());
