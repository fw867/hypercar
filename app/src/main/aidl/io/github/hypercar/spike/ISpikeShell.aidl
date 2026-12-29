// SPIKE-P0：跑在 Shizuku UserService 进程（shell UID）里的最小接口。
// 只做「建一块能托管别人 App 的公共虚拟屏」+「把触摸按 displayId 注入进去」。
package io.github.hypercar.spike;

import android.os.ParcelFileDescriptor;
import android.media.session.MediaSession.Token;
import android.os.SharedMemory;
import android.view.Surface;
import android.view.MotionEvent;
import io.github.hypercar.spike.ICallAudioRoute;
import io.github.hypercar.spike.IMapCardTouchAdmission;
import io.github.hypercar.spike.IPlaybackMediaRefreshAdmission;

import io.github.hypercar.spike.IWechatAudioOffer;
import io.github.hypercar.spike.IWechatClickGuard;

import io.github.hypercar.spike.IShortVideoKey;

interface ISpikeShell {
    /** 返回 "OK id=<n> flags=0x<hex>" 或 "ERR ..."。 */
    String createDisplay(IBinder owner, in Surface surface, int width, int height, int dpi, int flags, String name);

    String releaseDisplay();

    /** P2：只释放指定 display（D1 首页与 D2 地图同时存在时用）。 */
    String releaseDisplayById(int displayId);

    String status();

    /**
     * 物理主屏硬件断电/点亮（scrcpy -S 同款）：系统仍认为亮屏，不锁屏/不进 Doze，
     * 独立显示组的虚拟屏继续渲染。返回是否成功。
     */
    boolean setPhysicalScreenPower(boolean on);

    /** 实时流式注入单条 DOWN(0)/UP(1)/MOVE(2)/CANCEL(3) 事件（异步模式，跟手拖动用）。 */
    String motion(int displayId, int action, int x, int y, long downTimeMs);

    /** 单击。返回 "OK <耗时µs>" 或 "ERR ..."。 */
    String tap(int displayId, int x, int y);

    /** 单指拖动。 */
    String swipe(int displayId, int x1, int y1, int x2, int y2, int durationMs);

    /** 双指缩放（两指沿水平方向对称开合）。 */
    String pinch(int displayId, int cx, int cy, int fromRadius, int toRadius, int steps);

    /** 输入通道是否可用（反射注入是否成功）。 */
    String inputState();

    /** Shell REMOTE_SUBMIX playback capture, 48 kHz stereo PCM16, bound to the caller's life. */
    ParcelFileDescriptor startAudioCapture(IBinder owner);
    void stopAudioCapture();
    String audioCaptureStatus();
    /** Keep the task/display alive while switching between the card texture and full-screen encoder. */
    String updateDisplaySurface(int displayId, in Surface surface, int width, int height, int dpi);
    /** 有界经典可发现；owner 死亡、显式停止或独立计时到期后结束。 */
    String startBluetoothDiscoverable(IBinder owner, String token, int seconds);
    String stopBluetoothDiscoverable(String token);
    /** Select only this app's active local-only Wi-Fi request, using shell NETWORK_SETTINGS. */
    String startWifiSelection(IBinder owner, String token, String ssid, String bssid, int uid, int protocolFrequency);
    String stopWifiSelection(String token);

    /** Release stale projection displays, retaining only the named map and detaching its surface. */
    String prepareProjection(String retainedMapName);

    /** Preserve the complete card gesture, including cancellation and any available pointers. */
    String touchEvent(int displayId, in MotionEvent event);

    /** [0]=MEDIA excluding navigation UID, [1]=navigation UID only; one policy, two PCM sinks. */
    ParcelFileDescriptor[] startSplitAudioCapture(IBinder owner, int navigationUid);

    String consoleKey(int displayId, int keyCode, int metaState);
    String readDisplayImePolicy(int displayId);

    /** Copy only the focused native AMap card's UID-owned layers into the caller's bounded RGBA buffer. */
    int[] captureInstrumentMap(IBinder owner, int displayId, int width, int height,
                               int areaWidth, int areaHeight, boolean fillBackground, int cropLeft, int cropTop, in SharedMemory pixels);

    ParcelFileDescriptor openCallAudio(IBinder owner, long token, long offer, String callId, int rate, ICallAudioRoute route);
    void closeCallAudio(long token, long offer);
    /** Lease, retry key, first diagnostic sequence, then sanitized diagnostics after the given cursor. */
    String[] pollCallAudioIdentity(boolean verify, long publishedThrough);
    String callAudioStatus();

    /** Read-only check for one exact SSID. */
    boolean hasSavedWifiWithAutojoin(String ssid);
    boolean isWifiStationJoiningOrConnected(String ssid);
    String callAudioOfferStatus(long token, long offer);
    void revokeCallAudio(long token, long offer);
    boolean setCallOutputJournal(in ParcelFileDescriptor journal, int bootCount);
    boolean hasCallOutputJournal();
    boolean attachCallAudioBroker(IBinder broker);
    /** Watches the app process, independently of the Shizuku daemon binder. */
    boolean attachHost(IBinder host);
    /** Capture identity plus main-page status, status alone, or ["focused", parentUniqueId] for focus without pixels. */
    String[] observeCarWithMap();
    /** [width, height] on success, null for a missed sample, [] for a retired CarLife+ window. */
    int[] captureCarWithMap(IBinder owner, in String[] identity,
                           int areaWidth, int areaHeight, boolean fillBackground, int cropLeft, int cropTop, in SharedMemory pixels);
    /** Media pipe includes a byte count and CLOCK_MONOTONIC sample timestamp per block. */
    ParcelFileDescriptor[] startTimedAudioCapture(IBinder owner, int navigationUid);

    /** Consult the app after acquiring the shell display lock and just before injection. */
    String touchMapCard(int displayId, in MotionEvent event, IMapCardTouchAdmission admission);

    /** Deliver a guarded AMap activity intent directly to ActivityManager. */
    String startAmapActivity(int displayId, int layout, int entry, IMapCardTouchAdmission admission);

    /** Queue one recorder refresh on the media reader of this capture owner. */
    boolean requestPlaybackMediaRefresh(IBinder owner, IPlaybackMediaRefreshAdmission admission);

    String renewBluetoothDiscoverable(String token);
    boolean isWifiSelectionAwaitingChoice(String token);

    /** Release the owned media display only if Android confirms it will finish the remaining activities. */
    String closeMediaCardDisplay(int displayId);

    /** Read-only discovery restricted to Car+ owned virtual displays. */
    String[] observeCarPlusMap();
    ParcelFileDescriptor[] startWechatSplitCapture(IBinder owner, int navigationUid, int wechatUid, IWechatAudioOffer offer);
    void setWechatIncoming(IBinder owner, boolean incoming);
    boolean findWechatVoiceWindow(String caller);
    boolean clickWechatVoiceButton(String caller, boolean answer, IWechatClickGuard guard);
    String[] observeSystemCarLifeMap(String ownerPackage);
    String restoreProjectionDisplayPower(IBinder owner, int displayId);
    /** Number of players exclusively on remote submix per media/navigation lane, -1 if mixed. */
    int[] divertedPlaybackCounts();
    IBinder observeShortVideoKey(String host, int panelId, String panelPackage);
    String routeShortVideoKey(IBinder observation, boolean next, IShortVideoKey key);
    boolean sameShortVideoTarget(IBinder first, IBinder second);
    String restoreCurrentProjectionPower(IBinder owner, int displayId, IMapCardTouchAdmission admission);
    String detachMapSurface(IBinder owner, int displayId, IMapCardTouchAdmission admission);
    /** Visible guidance fields from the caller's dedicated Baidu map display only. */
    String readBaiduGuidance(IBinder owner, int displayId);
    /** Read-only final check of a previously identified Xiaomi CarWith map window. */
    boolean matchesCarWithMapWindow(IBinder owner, in String[] identity);
    /** Second-stage recovery only for an owned, isolated home display. */
    String reconnectLockedHomeSurface(IBinder owner, int displayId, in Surface surface, IMapCardTouchAdmission admission);
    /** Re-submit only the current home or fullscreen map output, without resizing it. */
    boolean refreshLockedProjectionSurface(IBinder owner, int displayId, in Surface surface, boolean map, IMapCardTouchAdmission admission);
    /** Only a visible app pane, never the map, home or an idle player display. */
    String restoreCurrentMediaPower(IBinder owner, int displayId, IMapCardTouchAdmission admission);
    /** Require complete output evidence for Corsair. Never downgrade to the legacy query. */
    int[] corsairDivertedPlaybackCounts();
    boolean seekAppleMusic(in Token token, String mediaId, long positionMs, IPlaybackMediaRefreshAdmission admission);
    /** Finish only the verified UCar display; never stop the package. */
    String closeUcarDisplay(IBinder owner, int displayId, boolean retiring, boolean finishUcar,
                            boolean lastAttempt, IMapCardTouchAdmission admission);
    String reconnectAmapSurface(IBinder owner, int displayId, in Surface surface, IMapCardTouchAdmission admission);
    /** Only re-focus an existing map task on its own display. Never launch an activity. */
    String restoreMapFocus(IBinder owner, int displayId, int taskId, long issuedMs, IMapCardTouchAdmission admission);
    /** Only a verified Xiaomi CarWith Baidu window, never a display ID supplied on its own. */
    String readCarWithBaiduGuidance(IBinder owner, in String[] identity);
    /** Verify the foreground task of a leased self-drawn map display. */
    int currentInstrumentTask(IBinder owner, int displayId, String mapId);
    /** The owner and target kind must match the actual virtual display, never the home display. */
    String touchProjection(IBinder owner, int displayId, in MotionEvent event, boolean media,
                           boolean waitForFinish, IMapCardTouchAdmission admission);
    String restoreProjectionFocus(IBinder owner, int displayId, int taskId, String packageName,
                                  boolean media, long issuedMs, IMapCardTouchAdmission admission);
    // Append only. Existing call and split-capture transaction numbers must not change.
    boolean watchCarPlusWechat(IBinder owner, long token, IWechatAudioOffer offer);
    void stopCarPlusWechat(IBinder owner);
    boolean endCarPlusWechat(long token, long attempt, IWechatClickGuard guard);
    boolean matchesCarPlusWechat(long token, long attempt);
}
