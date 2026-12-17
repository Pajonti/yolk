import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';
import {
  computeRemainingAtRate,
  formatAudioTime,
  resolveChapterForTime,
  useAudioPlayerStore,
} from '@/stores/audioPlayer';

describe('Phase 3 Audio Player Store & Helpers', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
  });

  it('formats durations over 100 hours cleanly as HH:MM:SS', () => {
    expect(formatAudioTime(75)).toBe('01:15');
    expect(formatAudioTime(3661)).toBe('01:01:01');
    expect(formatAudioTime(125 * 3600 + 4 * 60 + 9, true)).toBe('125:04:09');
  });

  it('recalculates remaining time dynamically across 0.5x to 10.0x playback speed', () => {
    expect(computeRemainingAtRate(0, 600, 1.0)).toBe(600);
    expect(computeRemainingAtRate(0, 600, 2.0)).toBe(300);
    expect(computeRemainingAtRate(0, 600, 10.0)).toBe(60);
    expect(computeRemainingAtRate(100, 600, 0.5)).toBe(1000);
  });

  it('resolves active chapter & smart previous chapter (>3s restarts current)', () => {
    const chapters = [
      { id: 0, start: 0, end: 120, title: 'Prologue', locked: false },
      { id: 1, start: 120, end: 360, title: 'Chapter 1', locked: false },
    ];
    expect(resolveChapterForTime(chapters, 125)?.title).toBe('Chapter 1');

    const store = useAudioPlayerStore();
    store.session = {
      sessionId: 's1',
      itemType: 'WORK',
      workId: 'w1',
      podcastId: null,
      podcastEpisodeId: null,
      mediaFileId: 'm1',
      title: 'Dune',
      author: 'Frank Herbert',
      coverUrl: null,
      playMethod: 'DIRECT',
      negotiationReason: 'DIRECT',
      hlsPlaylistUrl: null,
      currentTimeSeconds: 130,
      durationSeconds: 360,
      tracks: [{ index: 0, fileName: 'dune.mp3', startOffset: 0, duration: 360, mimeType: 'audio/mpeg', streamUrl: '/api/v1/audio/stream/m1' }],
      chapters,
      bookmarks: [],
    };
    store.duration = 360;
    store.currentTime = 130; // 10s into Chapter 1 -> smart prev restarts Chapter 1 at 120s
    store.previousChapter();
    expect(store.currentTime).toBe(120);

    // Within first 3s of Chapter 1 -> jumps to Prologue (0s)
    store.currentTime = 121;
    store.previousChapter();
    expect(store.currentTime).toBe(0);
  });

  it('handles WS AUDIO_PROGRESS_SYNC silently when paused and surfaces conflict banner when playing', () => {
    const store = useAudioPlayerStore();
    store.session = {
      sessionId: 'local-sess',
      itemType: 'WORK',
      workId: 'w1',
      podcastId: null,
      podcastEpisodeId: null,
      mediaFileId: 'm1',
      title: 'Foundation',
      author: 'Asimov',
      coverUrl: null,
      playMethod: 'DIRECT',
      negotiationReason: 'DIRECT',
      hlsPlaylistUrl: null,
      currentTimeSeconds: 10,
      durationSeconds: 600,
      tracks: [{ index: 0, fileName: 'f.mp3', startOffset: 0, duration: 600, mimeType: 'audio/mpeg', streamUrl: '/s' }],
      chapters: [],
      bookmarks: [],
    };
    store.duration = 600;
    store.currentTime = 10;
    store.playing = false;

    // Paused -> silent seek to remote position
    store.handleRealtimeEvent('AUDIO_PROGRESS_SYNC', {
      sessionId: 'other-sess',
      workId: 'w1',
      currentTimeSeconds: 140,
      deviceName: 'Plappa iOS',
    });
    expect(store.currentTime).toBe(140);
    expect(store.remoteConflict).toBeNull();

    // Playing -> raises dual-playback conflict banner without jarring seek
    store.playing = true;
    store.handleRealtimeEvent('AUDIO_PROGRESS_SYNC', {
      sessionId: 'other-sess',
      workId: 'w1',
      currentTimeSeconds: 260,
      deviceName: 'Plappa iOS',
    });
    expect(store.currentTime).toBe(140);
    expect(store.remoteConflict?.deviceName).toBe('Plappa iOS');
    expect(store.remoteConflict?.currentTimeSeconds).toBe(260);
    store.acceptRemoteConflict();
    expect(store.currentTime).toBe(260);
    expect(store.remoteConflict).toBeNull();
  });

  it('manages sleep timer modes (timed, +/-5m adjustment, End-of-Chapter) and clamps speed 0.5x-10x', () => {
    vi.useFakeTimers();
    const store = useAudioPlayerStore();
    store.setSpeed(12.5);
    expect(store.playbackRate).toBe(10);
    store.setSpeed(0.2);
    expect(store.playbackRate).toBe(0.5);

    store.setSleepTimerMinutes(10);
    expect(store.sleepTimerMode).toBe('timed');
    expect(store.sleepRemainingSeconds).toBe(600);
    store.adjustSleepTimer(5);
    expect(store.sleepRemainingSeconds).toBe(900);

    store.setSleepEndOfChapter();
    expect(store.sleepTimerMode).toBe('eoc');
    store.clearSleepTimer();
    expect(store.sleepTimerMode).toBe('off');
    vi.useRealTimers();
  });
});
