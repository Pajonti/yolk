import { computed, ref } from 'vue';
import { defineStore } from 'pinia';
import Hls from 'hls.js';
import { apiRequest } from '@/api/client';
import type {
  AudioBookmarkView,
  AudioChapterView,
  PlaybackSessionView,
  ResolvedPlaylistItemView,
} from '@/api/types';

export interface QueueItem {
  itemType: 'WORK' | 'PODCAST_EPISODE';
  itemId: string;
  title: string;
  subtitle?: string | null;
  coverUrl?: string | null;
  durationSeconds?: number;
}

export interface RemoteConflictBanner {
  sessionId: string;
  currentTimeSeconds: number;
  deviceName: string;
}

export const SPEED_PRESETS = [0.75, 1, 1.25, 1.5, 1.75, 2, 2.5, 3, 5, 10] as const;
export const SKIP_INTERVAL_OPTIONS = [10, 15, 30, 60, 120, 300] as const;

/**
 * Formats seconds as HH:MM:SS (supporting durations > 100 hours) or MM:SS when under 1h.
 */
export function formatAudioTime(seconds: number, forceHours = false): string {
  const safe = Math.max(0, Math.floor(Number.isFinite(seconds) ? seconds : 0));
  const h = Math.floor(safe / 3600);
  const m = Math.floor((safe % 3600) / 60);
  const s = safe % 60;
  const pad = (n: number) => String(n).padStart(2, '0');
  if (h > 0 || forceHours) {
    return `${pad(h)}:${pad(m)}:${pad(s)}`;
  }
  return `${pad(m)}:${pad(s)}`;
}

/**
 * Computes rate-adjusted remaining playback time in seconds (e.g. 600s left at 2.0x = 300s).
 */
export function computeRemainingAtRate(currentTime: number, duration: number, rate: number): number {
  const rem = Math.max(0, duration - currentTime);
  const safeRate = Math.max(0.5, Math.min(10, rate || 1));
  return rem / safeRate;
}

/**
 * Finds the active chapter for a given playback position.
 */
export function resolveChapterForTime(chapters: AudioChapterView[], timeSec: number): AudioChapterView | null {
  if (!chapters.length) return null;
  for (let i = chapters.length - 1; i >= 0; i--) {
    const ch = chapters[i]!;
    if (timeSec >= ch.start - 0.15) return ch;
  }
  return chapters[0] ?? null;
}

export const useAudioPlayerStore = defineStore('audioPlayer', () => {
  const session = ref<PlaybackSessionView | null>(null);
  const playing = ref(false);
  const buffering = ref(false);
  const currentTime = ref(0);
  const duration = ref(0);
  const bufferedSeconds = ref(0);
  const transcodedSeconds = ref(0);
  const hlsBaseOffset = ref(0);
  const activeTrackIndex = ref(0);
  const playbackRate = ref(1.0);
  const volume = ref(1.0);
  const muted = ref(false);
  const skipBackwardSeconds = ref(15);
  const skipForwardSeconds = ref(30);
  const chapterTrackMode = ref(false);
  const drawerOpen = ref(false);
  const drawerTab = ref<'chapters' | 'bookmarks' | 'queue' | 'sleep'>('chapters');

  // Sleep timer state
  const sleepTimerMode = ref<'off' | 'timed' | 'eoc'>('off');
  const sleepRemainingSeconds = ref(0);
  const sleepFadeActive = ref(false);

  // Queue state
  const queue = ref<QueueItem[]>([]);
  const queueIndex = ref(-1);

  // Sync resilience & multi-device conflict
  const consecutiveSyncFailures = ref(0);
  const remoteConflict = ref<RemoteConflictBanner | null>(null);
  const chromecastAvailable = ref(false);
  const activeToolProgress = ref<{ jobId: string; toolType: string; workId: string; status: string; progressPercent: number; message: string } | null>(null);

  let audioEl: HTMLAudioElement | null = null;
  let hlsInstance: Hls | null = null;
  let syncInterval: ReturnType<typeof setInterval> | null = null;
  let sleepInterval: ReturnType<typeof setInterval> | null = null;
  let accumulatedListenSec = 0;
  let lastTickAt = 0;
  let hls404Retries = 0;
  let baseVolumeBeforeFade = 1.0;

  const isVisible = computed(() => session.value !== null);
  const currentChapter = computed(() =>
    session.value ? resolveChapterForTime(session.value.chapters, currentTime.value) : null,
  );
  const remainingBookRealSeconds = computed(() =>
    computeRemainingAtRate(currentTime.value, duration.value, playbackRate.value),
  );
  const remainingChapterRealSeconds = computed(() => {
    if (!currentChapter.value) return remainingBookRealSeconds.value;
    return computeRemainingAtRate(currentTime.value, currentChapter.value.end, playbackRate.value);
  });

  // Progress bar range (either full book or active chapter)
  const displayStart = computed(() => (chapterTrackMode.value && currentChapter.value ? currentChapter.value.start : 0));
  const displayEnd = computed(() =>
    chapterTrackMode.value && currentChapter.value ? Math.max(currentChapter.value.end, currentChapter.value.start + 1) : Math.max(duration.value, 1),
  );
  const displayPlayedPercent = computed(() => {
    const span = displayEnd.value - displayStart.value;
    if (span <= 0) return 0;
    return Math.max(0, Math.min(100, ((currentTime.value - displayStart.value) / span) * 100));
  });
  const displayBufferedPercent = computed(() => {
    const span = displayEnd.value - displayStart.value;
    if (span <= 0) return 0;
    return Math.max(displayPlayedPercent.value, Math.min(100, ((bufferedSeconds.value - displayStart.value) / span) * 100));
  });
  const displayTranscodedPercent = computed(() => {
    const span = displayEnd.value - displayStart.value;
    if (span <= 0) return 0;
    if (session.value?.playMethod === 'DIRECT') return 100;
    return Math.max(displayBufferedPercent.value, Math.min(100, ((transcodedSeconds.value - displayStart.value) / span) * 100));
  });

  function detectSupportedMimeTypes(): string[] {
    if (typeof document === 'undefined') return ['audio/mpeg', 'audio/mp4'];
    const probe = document.createElement('audio');
    const candidates = ['audio/mpeg', 'audio/mp4', 'audio/ogg', 'audio/opus', 'audio/wav', 'audio/aac', 'audio/flac'];
    return candidates.filter((m) => probe.canPlayType(m) !== '');
  }

  function detectChromecast(): void {
    if (typeof window === 'undefined') return;
    const isHttps = window.location.protocol === 'https:' || window.location.hostname === 'localhost';
    const w = window as unknown as { chrome?: { cast?: { isAvailable?: boolean } } };
    chromecastAvailable.value = Boolean(isHttps && w.chrome?.cast?.isAvailable);
  }

  function bindAudioElement(el: HTMLAudioElement | null): void {
    audioEl = el;
    detectChromecast();
    if (!audioEl) return;
    audioEl.playbackRate = playbackRate.value;
    audioEl.volume = muted.value ? 0 : volume.value;

    audioEl.onplay = () => {
      playing.value = true;
      lastTickAt = Date.now();
      updateMediaSessionState();
    };
    audioEl.onpause = () => {
      playing.value = false;
      void syncProgressNow(false);
      updateMediaSessionState();
    };
    audioEl.onwaiting = () => {
      buffering.value = true;
    };
    audioEl.oncanplay = () => {
      buffering.value = false;
    };
    audioEl.ontimeupdate = () => {
      if (!audioEl || !session.value) return;
      const now = Date.now();
      if (playing.value && lastTickAt > 0) {
        const dt = (now - lastTickAt) / 1000;
        if (dt > 0 && dt < 5) accumulatedListenSec += dt;
      }
      lastTickAt = now;

      if (session.value.playMethod === 'HLS') {
        currentTime.value = hlsBaseOffset.value + audioEl.currentTime;
      } else {
        const tr = session.value.tracks[activeTrackIndex.value];
        currentTime.value = (tr ? tr.startOffset : 0) + audioEl.currentTime;
      }

      if (audioEl.buffered.length > 0) {
        const bufEnd = audioEl.buffered.end(audioEl.buffered.length - 1);
        bufferedSeconds.value =
          session.value.playMethod === 'HLS'
            ? hlsBaseOffset.value + bufEnd
            : (session.value.tracks[activeTrackIndex.value]?.startOffset ?? 0) + bufEnd;
        transcodedSeconds.value = Math.max(transcodedSeconds.value, bufferedSeconds.value);
      }

      // End-of-Chapter sleep timer check
      if (sleepTimerMode.value === 'eoc' && currentChapter.value) {
        const rem = currentChapter.value.end - currentTime.value;
        sleepRemainingSeconds.value = Math.max(0, rem);
        applySleepFade(rem);
        if (rem <= 0.4) {
          finishSleepTimer();
        }
      }
      updateMediaSessionPosition();
    };
    audioEl.onended = () => {
      void handleTrackEnded();
    };
    audioEl.onerror = () => {
      if (session.value && session.value.playMethod === 'DIRECT') {
        // Automatic fallback to HLS transcoding if browser cannot decode Direct Play codec!
        void fallbackToHls();
      }
    };
  }

  async function startWork(workId: string, opts?: { forceTranscode?: boolean; startTimeSeconds?: number }): Promise<void> {
    await closeSession(false);
    const data = await apiRequest<PlaybackSessionView>(`/api/v1/audio/play/work/${workId}`, {
      method: 'POST',
      body: {
        deviceName: navigator?.userAgent?.slice(0, 48) ?? 'Yolk Web',
        clientName: 'Yolk Web',
        supportedMimeTypes: detectSupportedMimeTypes(),
        forceTranscode: opts?.forceTranscode ?? false,
        startTimeSeconds: opts?.startTimeSeconds ?? null,
      },
    });
    await mountSession(data);
  }

  async function startEpisode(episodeId: string, opts?: { forceTranscode?: boolean; startTimeSeconds?: number }): Promise<void> {
    await closeSession(false);
    const data = await apiRequest<PlaybackSessionView>(`/api/v1/audio/play/episode/${episodeId}`, {
      method: 'POST',
      body: {
        deviceName: navigator?.userAgent?.slice(0, 48) ?? 'Yolk Web',
        clientName: 'Yolk Web',
        supportedMimeTypes: detectSupportedMimeTypes(),
        forceTranscode: opts?.forceTranscode ?? false,
        startTimeSeconds: opts?.startTimeSeconds ?? null,
      },
    });
    await mountSession(data);
  }

  async function playPlaylist(items: ResolvedPlaylistItemView[], startIndex = 0): Promise<void> {
    const playable = items.filter((i) => i.playable);
    if (!playable.length) return;
    queue.value = playable.map((i) => ({
      itemType: i.itemType,
      itemId: i.itemId,
      title: i.title,
      subtitle: i.subtitle,
      coverUrl: i.coverUrl,
      durationSeconds: i.durationSeconds,
    }));
    queueIndex.value = Math.max(0, Math.min(startIndex, queue.value.length - 1));
    await playQueueIndex(queueIndex.value);
  }

  function enqueue(item: QueueItem): void {
    queue.value.push(item);
    if (!session.value) {
      queueIndex.value = queue.value.length - 1;
      void playQueueIndex(queueIndex.value);
    }
  }

  async function playQueueIndex(idx: number): Promise<void> {
    const item = queue.value[idx];
    if (!item) return;
    queueIndex.value = idx;
    if (item.itemType === 'WORK') {
      await startWork(item.itemId);
    } else {
      await startEpisode(item.itemId);
    }
  }

  async function mountSession(data: PlaybackSessionView): Promise<void> {
    session.value = data;
    currentTime.value = data.currentTimeSeconds || 0;
    duration.value = data.durationSeconds || 0;
    bufferedSeconds.value = currentTime.value;
    transcodedSeconds.value = data.playMethod === 'DIRECT' ? duration.value : currentTime.value;
    hlsBaseOffset.value = data.playMethod === 'HLS' ? currentTime.value : 0;
    consecutiveSyncFailures.value = 0;
    remoteConflict.value = null;
    accumulatedListenSec = 0;
    hls404Retries = 0;

    if (data.playMethod === 'HLS' && data.hlsPlaylistUrl) {
      attachHls(data.hlsPlaylistUrl);
    } else {
      loadDirectTrackAtGlobalTime(currentTime.value, true);
    }

    setupMediaSession();
    startSyncHeartbeat();
  }

  function attachHls(playlistUrl: string): void {
    destroyHls();
    if (!audioEl) return;
    if (Hls.isSupported()) {
      const hls = new Hls({
        enableWorker: true,
        xhrSetup: (xhr) => {
          xhr.withCredentials = true;
        },
      });
      hlsInstance = hls;
      hls.loadSource(playlistUrl);
      hls.attachMedia(audioEl);
      hls.on(Hls.Events.MANIFEST_PARSED, () => {
        if (!audioEl) return;
        audioEl.playbackRate = playbackRate.value;
        void audioEl.play().catch(() => {});
      });
      hls.on(Hls.Events.LEVEL_LOADED, (_ev, data) => {
        if (data.details?.totalduration) {
          transcodedSeconds.value = Math.max(transcodedSeconds.value, hlsBaseOffset.value + data.details.totalduration);
        }
      });
      hls.on(Hls.Events.ERROR, (_ev, data) => {
        if (data.fatal) {
          if (data.type === Hls.ErrorTypes.NETWORK_ERROR && hls404Retries < 4) {
            hls404Retries++;
            setTimeout(() => hls.startLoad(), 700 * hls404Retries);
          } else if (data.type === Hls.ErrorTypes.MEDIA_ERROR) {
            hls.recoverMediaError();
          }
        }
      });
    } else if (audioEl.canPlayType('application/vnd.apple.mpegurl')) {
      audioEl.src = playlistUrl;
      audioEl.playbackRate = playbackRate.value;
      void audioEl.play().catch(() => {});
    }
  }

  function destroyHls(): void {
    if (hlsInstance) {
      hlsInstance.destroy();
      hlsInstance = null;
    }
  }

  function loadDirectTrackAtGlobalTime(globalSec: number, autoPlay: boolean): void {
    destroyHls();
    if (!session.value || !audioEl) return;
    const tracks = session.value.tracks;
    if (!tracks.length) return;
    let idx = tracks.length - 1;
    for (let i = 0; i < tracks.length; i++) {
      const tr = tracks[i]!;
      if (globalSec < tr.startOffset + tr.duration || i === tracks.length - 1) {
        idx = i;
        break;
      }
    }
    const tr = tracks[idx]!;
    const localSec = Math.max(0, globalSec - tr.startOffset);
    const sameTrack = activeTrackIndex.value === idx && audioEl.src.endsWith(tr.streamUrl);
    activeTrackIndex.value = idx;

    if (!sameTrack) {
      audioEl.src = tr.streamUrl;
      audioEl.load();
    }
    audioEl.currentTime = localSec;
    audioEl.playbackRate = playbackRate.value;
    if (autoPlay) {
      void audioEl.play().catch(() => {});
    }
  }

  async function fallbackToHls(): Promise<void> {
    if (!session.value) return;
    const pos = currentTime.value;
    if (session.value.itemType === 'WORK' && session.value.workId) {
      await startWork(session.value.workId, { forceTranscode: true, startTimeSeconds: pos });
    } else if (session.value.podcastEpisodeId) {
      await startEpisode(session.value.podcastEpisodeId, { forceTranscode: true, startTimeSeconds: pos });
    }
  }

  function togglePlay(): void {
    if (!audioEl || !session.value) return;
    if (audioEl.paused) {
      void audioEl.play().catch(() => {});
    } else {
      audioEl.pause();
    }
  }

  async function seekTo(targetSec: number): Promise<void> {
    if (!session.value) return;
    const clamped = Math.max(0, Math.min(duration.value || targetSec, targetSec));
    currentTime.value = clamped;

    if (session.value.playMethod === 'HLS') {
      const withinWindow = clamped >= hlsBaseOffset.value && clamped <= transcodedSeconds.value;
      if (withinWindow && audioEl) {
        audioEl.currentTime = Math.max(0, clamped - hlsBaseOffset.value);
      } else {
        // Dynamic server-side FFmpeg HLS seek!
        const res = await apiRequest<{ startTimeSeconds: number; playlistUrl: string }>(
          `/api/v1/audio/hls/${session.value.sessionId}/seek?seconds=${clamped.toFixed(2)}`,
          { method: 'POST' },
        );
        hlsBaseOffset.value = res.startTimeSeconds;
        transcodedSeconds.value = res.startTimeSeconds;
        attachHls(`${res.playlistUrl}?t=${Date.now()}`);
      }
    } else {
      loadDirectTrackAtGlobalTime(clamped, playing.value);
    }
  }

  function skipBackward(): void {
    void seekTo(currentTime.value - skipBackwardSeconds.value);
  }

  function skipForward(): void {
    void seekTo(currentTime.value + skipForwardSeconds.value);
  }

  function previousChapter(): void {
    if (!session.value?.chapters.length) {
      void seekTo(0);
      return;
    }
    const ch = currentChapter.value;
    if (!ch) return;
    // Smart previous: if more than 3 seconds into current chapter, restart current chapter!
    if (currentTime.value - ch.start > 3.0) {
      void seekTo(ch.start);
      return;
    }
    const idx = session.value.chapters.findIndex((c) => c.id === ch.id);
    const prev = session.value.chapters[Math.max(0, idx - 1)];
    if (prev) void seekTo(prev.start);
  }

  function nextChapter(): void {
    if (!session.value?.chapters.length) return;
    const ch = currentChapter.value;
    if (!ch) return;
    const idx = session.value.chapters.findIndex((c) => c.id === ch.id);
    const next = session.value.chapters[idx + 1];
    if (next) void seekTo(next.start);
  }

  function setSpeed(rate: number): void {
    const clamped = Math.round(Math.max(0.5, Math.min(10.0, rate)) * 100) / 100;
    playbackRate.value = clamped;
    if (audioEl) {
      audioEl.playbackRate = clamped;
    }
  }

  function setVolume(vol: number): void {
    const clamped = Math.max(0, Math.min(1, vol));
    volume.value = clamped;
    baseVolumeBeforeFade = clamped;
    if (audioEl && !muted.value) {
      audioEl.volume = clamped;
    }
  }

  function toggleMute(): void {
    muted.value = !muted.value;
    if (audioEl) {
      audioEl.volume = muted.value ? 0 : volume.value;
    }
  }

  // ---- Sleep Timer with EoC & smooth 30s volume fade-out ----

  function setSleepTimerMinutes(minutes: number): void {
    clearSleepTimer();
    if (minutes <= 0) return;
    sleepTimerMode.value = 'timed';
    sleepRemainingSeconds.value = minutes * 60;
    baseVolumeBeforeFade = volume.value;
    sleepInterval = setInterval(() => {
      if (!playing.value) return;
      sleepRemainingSeconds.value = Math.max(0, sleepRemainingSeconds.value - 1);
      applySleepFade(sleepRemainingSeconds.value);
      if (sleepRemainingSeconds.value <= 0) {
        finishSleepTimer();
      }
    }, 1000);
  }

  function adjustSleepTimer(deltaMinutes: number): void {
    if (sleepTimerMode.value !== 'timed') {
      if (deltaMinutes > 0) setSleepTimerMinutes(deltaMinutes);
      return;
    }
    const next = sleepRemainingSeconds.value + deltaMinutes * 60;
    if (next <= 0) {
      clearSleepTimer();
    } else {
      sleepRemainingSeconds.value = next;
      if (next > 30 && audioEl && !muted.value) {
        sleepFadeActive.value = false;
        audioEl.volume = baseVolumeBeforeFade;
      }
    }
  }

  function setSleepEndOfChapter(): void {
    clearSleepTimer();
    sleepTimerMode.value = 'eoc';
    baseVolumeBeforeFade = volume.value;
    sleepRemainingSeconds.value = currentChapter.value ? Math.max(0, currentChapter.value.end - currentTime.value) : 0;
  }

  function applySleepFade(remainingSec: number): void {
    if (remainingSec <= 30 && remainingSec > 0) {
      sleepFadeActive.value = true;
      if (audioEl && !muted.value) {
        audioEl.volume = Math.max(0.02, baseVolumeBeforeFade * (remainingSec / 30));
      }
    } else {
      sleepFadeActive.value = false;
    }
  }

  function finishSleepTimer(): void {
    if (audioEl) {
      audioEl.pause();
      if (!muted.value) audioEl.volume = baseVolumeBeforeFade;
    }
    clearSleepTimer();
  }

  function clearSleepTimer(): void {
    if (sleepInterval) {
      clearInterval(sleepInterval);
      sleepInterval = null;
    }
    sleepTimerMode.value = 'off';
    sleepRemainingSeconds.value = 0;
    sleepFadeActive.value = false;
    if (audioEl && !muted.value) {
      audioEl.volume = baseVolumeBeforeFade;
    }
  }

  // ---- Audio Bookmarks ----

  async function addBookmark(title?: string): Promise<AudioBookmarkView | null> {
    if (!session.value?.workId) return null;
    const label = title?.trim() || `${currentChapter.value?.title ?? 'Signet'} @ ${formatAudioTime(currentTime.value)}`;
    const bm = await apiRequest<AudioBookmarkView>(`/api/v1/audio/works/${session.value.workId}/bookmarks`, {
      method: 'POST',
      body: {
        timeSeconds: currentTime.value,
        title: label,
        color: 'amber',
        chapterTitle: currentChapter.value?.title ?? null,
      },
    });
    session.value.bookmarks = [...session.value.bookmarks, bm].sort((a, b) => a.timeSeconds - b.timeSeconds);
    return bm;
  }

  async function deleteBookmark(bookmarkId: string): Promise<void> {
    if (!session.value) return;
    await apiRequest(`/api/v1/audio/bookmarks/${bookmarkId}`, { method: 'DELETE' });
    session.value.bookmarks = session.value.bookmarks.filter((b) => b.id !== bookmarkId);
  }

  // ---- Sync Heartbeat, Track End & WebSocket Handlers ----

  function startSyncHeartbeat(): void {
    stopSyncHeartbeat();
    syncInterval = setInterval(() => {
      if (playing.value && session.value) {
        void syncProgressNow(false);
      }
    }, 15_000);
  }

  function stopSyncHeartbeat(): void {
    if (syncInterval) {
      clearInterval(syncInterval);
      syncInterval = null;
    }
  }

  async function syncProgressNow(forceOverwrite: boolean): Promise<void> {
    if (!session.value) return;
    const delta = accumulatedListenSec;
    accumulatedListenSec = 0;
    try {
      await apiRequest(`/api/v1/audio/sessions/${session.value.sessionId}/sync`, {
        method: 'POST',
        body: {
          currentTimeSeconds: currentTime.value,
          timeListenedSeconds: delta,
          durationSeconds: duration.value,
          trackIndex: activeTrackIndex.value,
          forceOverwrite,
        },
      });
      consecutiveSyncFailures.value = 0;
    } catch {
      accumulatedListenSec += delta;
      consecutiveSyncFailures.value++;
    }
  }

  async function handleTrackEnded(): Promise<void> {
    if (!session.value) return;
    if (session.value.playMethod === 'DIRECT' && activeTrackIndex.value + 1 < session.value.tracks.length) {
      const nextTrack = session.value.tracks[activeTrackIndex.value + 1]!;
      loadDirectTrackAtGlobalTime(nextTrack.startOffset, true);
      return;
    }
    await syncProgressNow(true);
    // Auto-advance Queue!
    if (queueIndex.value >= 0 && queueIndex.value + 1 < queue.value.length) {
      await playQueueIndex(queueIndex.value + 1);
    } else {
      playing.value = false;
    }
  }

  async function closeSession(clearQueue = true): Promise<void> {
    stopSyncHeartbeat();
    clearSleepTimer();
    destroyHls();
    if (audioEl) {
      audioEl.pause();
      audioEl.removeAttribute('src');
    }
    const prev = session.value;
    session.value = null;
    playing.value = false;
    remoteConflict.value = null;
    if (clearQueue) {
      queue.value = [];
      queueIndex.value = -1;
    }
    if (prev) {
      await apiRequest(`/api/v1/audio/sessions/${prev.sessionId}/close`, {
        method: 'POST',
        body: {
          currentTimeSeconds: currentTime.value,
          timeListenedSeconds: accumulatedListenSec,
          durationSeconds: duration.value,
          trackIndex: activeTrackIndex.value,
          forceOverwrite: false,
        },
      }).catch(() => {});
    }
    accumulatedListenSec = 0;
  }

  function handleRealtimeEvent(type: string, payload: Record<string, unknown>): void {
    if (type === 'AUDIO_TOOL_PROGRESS') {
      activeToolProgress.value = {
        jobId: String(payload.jobId ?? ''),
        toolType: String(payload.toolType ?? ''),
        workId: String(payload.workId ?? ''),
        status: String(payload.status ?? ''),
        progressPercent: Number(payload.progressPercent ?? 0),
        message: String(payload.message ?? ''),
      };
      return;
    }
    if (type === 'STREAM_RESET' && session.value && payload.sessionId === session.value.sessionId) {
      const startSec = Number(payload.startTimeSeconds ?? 0);
      const url = String(payload.playlistUrl ?? session.value.hlsPlaylistUrl ?? '');
      hlsBaseOffset.value = startSec;
      transcodedSeconds.value = startSec;
      if (url) attachHls(`${url}?t=${Date.now()}`);
      return;
    }
    if (type === 'AUDIO_PROGRESS_SYNC' && session.value) {
      const remoteSessionId = String(payload.sessionId ?? '');
      if (remoteSessionId === session.value.sessionId) return;
      const sameItem =
        (session.value.itemType === 'WORK' && payload.workId === session.value.workId) ||
        (session.value.itemType === 'PODCAST_EPISODE' && payload.podcastEpisodeId === session.value.podcastEpisodeId);
      if (!sameItem) return;
      const remotePos = Number(payload.currentTimeSeconds ?? 0);
      if (Math.abs(remotePos - currentTime.value) < 3.0) return;

      if (!playing.value) {
        // Silent seek when paused!
        void seekTo(remotePos);
      } else {
        // Simultaneous dual-device playback conflict banner
        remoteConflict.value = {
          sessionId: remoteSessionId,
          currentTimeSeconds: remotePos,
          deviceName: String(payload.deviceName ?? 'Autre appareil'),
        };
      }
    }
  }

  function acceptRemoteConflict(): void {
    if (!remoteConflict.value) return;
    const pos = remoteConflict.value.currentTimeSeconds;
    remoteConflict.value = null;
    void seekTo(pos);
  }

  function dismissRemoteConflict(): void {
    remoteConflict.value = null;
  }

  // ---- Media Session API ----

  function setupMediaSession(): void {
    if (typeof navigator === 'undefined' || !('mediaSession' in navigator) || !session.value) return;
    try {
      const chapters = session.value.chapters.map((c) => ({
        title: c.title,
        startTime: c.start,
      }));
      const metaInit: MediaMetadataInit & { chapterInfo?: Array<{ title: string; startTime: number }> } = {
        title: session.value.title,
        artist: session.value.author ?? 'Yolk',
        artwork: session.value.coverUrl ? [{ src: session.value.coverUrl, sizes: '512x512', type: 'image/jpeg' }] : [],
        chapterInfo: chapters,
      };
      navigator.mediaSession.metadata = new MediaMetadata(metaInit);
      navigator.mediaSession.setActionHandler('play', () => togglePlay());
      navigator.mediaSession.setActionHandler('pause', () => togglePlay());
      navigator.mediaSession.setActionHandler('seekbackward', () => skipBackward());
      navigator.mediaSession.setActionHandler('seekforward', () => skipForward());
      navigator.mediaSession.setActionHandler('previoustrack', () => previousChapter());
      navigator.mediaSession.setActionHandler('nexttrack', () => nextChapter());
      navigator.mediaSession.setActionHandler('seekto', (details) => {
        if (typeof details.seekTime === 'number') void seekTo(details.seekTime);
      });
    } catch {
      // Browser does not support all MediaSession fields
    }
  }

  function updateMediaSessionState(): void {
    if (typeof navigator === 'undefined' || !('mediaSession' in navigator)) return;
    try {
      navigator.mediaSession.playbackState = playing.value ? 'playing' : 'paused';
    } catch {
      // ignore
    }
  }

  function updateMediaSessionPosition(): void {
    if (typeof navigator === 'undefined' || !('mediaSession' in navigator) || !duration.value) return;
    try {
      navigator.mediaSession.setPositionState?.({
        duration: Math.max(duration.value, currentTime.value),
        playbackRate: playbackRate.value,
        position: Math.min(duration.value, Math.max(0, currentTime.value)),
      });
    } catch {
      // ignore
    }
  }

  return {
    session,
    playing,
    buffering,
    currentTime,
    duration,
    bufferedSeconds,
    transcodedSeconds,
    playbackRate,
    volume,
    muted,
    skipBackwardSeconds,
    skipForwardSeconds,
    chapterTrackMode,
    drawerOpen,
    drawerTab,
    sleepTimerMode,
    sleepRemainingSeconds,
    sleepFadeActive,
    queue,
    queueIndex,
    consecutiveSyncFailures,
    remoteConflict,
    chromecastAvailable,
    activeToolProgress,
    isVisible,
    currentChapter,
    remainingBookRealSeconds,
    remainingChapterRealSeconds,
    displayStart,
    displayEnd,
    displayPlayedPercent,
    displayBufferedPercent,
    displayTranscodedPercent,
    bindAudioElement,
    startWork,
    startEpisode,
    playPlaylist,
    enqueue,
    playQueueIndex,
    togglePlay,
    seekTo,
    skipBackward,
    skipForward,
    previousChapter,
    nextChapter,
    setSpeed,
    setVolume,
    toggleMute,
    setSleepTimerMinutes,
    adjustSleepTimer,
    setSleepEndOfChapter,
    clearSleepTimer,
    addBookmark,
    deleteBookmark,
    syncProgressNow,
    closeSession,
    handleRealtimeEvent,
    acceptRemoteConflict,
    dismissRemoteConflict,
  };
});
