<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  Play,
  Pause,
  RotateCcw,
  RotateCw,
  SkipBack,
  SkipForward,
  Volume2,
  VolumeX,
  Moon,
  Bookmark,
  ChevronUp,
  ChevronDown,
  X,
  Trash2,
  AlertTriangle,
  Cast,
} from 'lucide-vue-next';
import {
  useAudioPlayerStore,
  formatAudioTime,
  resolveChapterForTime,
  SPEED_PRESETS,
  SKIP_INTERVAL_OPTIONS,
} from '@/stores/audioPlayer';
import { useToastStore } from '@/stores/toast';

const { t } = useI18n();
const player = useAudioPlayerStore();
const toast = useToastStore();

const audioRef = ref<HTMLAudioElement | null>(null);
const bookmarkTitle = ref('');
const customSleepMinutes = ref(25);
const hoverRatio = ref<number | null>(null);

onMounted(() => {
  player.bindAudioElement(audioRef.value);
});

function onBarMove(e: MouseEvent): void {
  const el = e.currentTarget as HTMLElement;
  const rect = el.getBoundingClientRect();
  if (rect.width <= 0) return;
  hoverRatio.value = Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
}

function onBarLeave(): void {
  hoverRatio.value = null;
}

function onBarClick(e: MouseEvent): void {
  const el = e.currentTarget as HTMLElement;
  const rect = el.getBoundingClientRect();
  if (rect.width <= 0) return;
  const ratio = Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
  const target = player.displayStart + ratio * (player.displayEnd - player.displayStart);
  void player.seekTo(target);
}

function hoverTimeSeconds(): number {
  if (hoverRatio.value === null) return 0;
  return player.displayStart + hoverRatio.value * (player.displayEnd - player.displayStart);
}

function hoverChapterLabel(): string {
  if (!player.session) return '';
  return resolveChapterForTime(player.session.chapters, hoverTimeSeconds())?.title ?? '';
}

function chapterNotchPercent(startSec: number): number | null {
  const span = player.displayEnd - player.displayStart;
  if (span <= 0) return null;
  const pct = ((startSec - player.displayStart) / span) * 100;
  return pct > 0 && pct < 100 ? pct : null;
}

async function handleAddBookmark(): Promise<void> {
  const bm = await player.addBookmark(bookmarkTitle.value);
  if (bm) {
    bookmarkTitle.value = '';
    toast.push(t('common.saved'), 'success');
  }
}

function requestChromecast(): void {
  const w = window as unknown as { cast?: { framework?: { CastContext?: { getInstance: () => { requestSession: () => Promise<void> } } } } };
  void w.cast?.framework?.CastContext?.getInstance().requestSession().catch(() => {});
}
</script>

<template>
  <!-- Always mounted audio element so playback never interrupts across routes or Read+Listen split -->
  <audio ref="audioRef" class="hidden" preload="metadata" crossorigin="use-credentials" />

  <div
    v-if="player.isVisible && player.session"
    id="yolk-audio-player-bar"
    class="fixed inset-x-0 bottom-0 z-50 border-t border-[var(--yolk-border)] bg-[var(--yolk-surface)] shadow-2xl"
  >
    <!-- Alert banner: 4+ consecutive sync failures -->
    <div
      v-if="player.consecutiveSyncFailures >= 4"
      class="flex items-center justify-between gap-2 bg-amber-500/15 px-4 py-1.5 text-xs text-amber-700 dark:text-amber-300 border-b border-amber-500/30"
    >
      <span class="flex items-center gap-1.5">
        <AlertTriangle class="h-3.5 w-3.5 shrink-0" />
        {{ t('audio.syncErrorBanner', { count: player.consecutiveSyncFailures }) }}
      </span>
      <button type="button" class="underline font-medium cursor-pointer" @click="player.syncProgressNow(false)">
        {{ t('common.refresh') }}
      </button>
    </div>

    <!-- Alert banner: simultaneous dual-device conflict -->
    <div
      v-if="player.remoteConflict"
      class="flex items-center justify-between gap-2 bg-blue-500/15 px-4 py-1.5 text-xs text-blue-700 dark:text-blue-300 border-b border-blue-500/30"
    >
      <span>
        {{ t('audio.conflictBanner') }} ({{ player.remoteConflict.deviceName }} —
        {{ formatAudioTime(player.remoteConflict.currentTimeSeconds, true) }})
      </span>
      <div class="flex items-center gap-2">
        <button type="button" class="rounded bg-blue-600 px-2 py-0.5 text-white font-medium cursor-pointer" @click="player.acceptRemoteConflict()">
          {{ t('audio.syncToRemote') }}
        </button>
        <button type="button" class="underline cursor-pointer" @click="player.dismissRemoteConflict()">
          {{ t('audio.dismiss') }}
        </button>
      </div>
    </div>

    <!-- Expandable Drawer (Chapters / Bookmarks / Queue / Sleep Timer & Speed) -->
    <div
      v-if="player.drawerOpen"
      class="max-h-80 overflow-y-auto border-b border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] px-4 py-3 text-sm"
    >
      <div class="max-w-7xl mx-auto space-y-3">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div class="inline-flex rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-0.5 text-xs">
            <button
              v-for="tab in (['chapters', 'bookmarks', 'queue', 'sleep'] as const)"
              :key="tab"
              type="button"
              class="rounded-md px-2.5 py-1 font-medium cursor-pointer"
              :style="player.drawerTab === tab ? { backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' } : undefined"
              @click="player.drawerTab = tab"
            >
              {{
                tab === 'chapters'
                  ? `${t('audio.chapters')} (${player.session.chapters.length})`
                  : tab === 'bookmarks'
                    ? `${t('audio.bookmarks')} (${player.session.bookmarks.length})`
                    : tab === 'queue'
                      ? `${t('audio.queue')} (${player.queue.length})`
                      : t('audio.sleepTimer')
              }}
            </button>
          </div>

          <div class="flex flex-wrap items-center gap-2 text-xs">
            <span class="rounded-full border border-[var(--yolk-border)] px-2 py-0.5 font-mono">
              {{ player.session.playMethod === 'HLS' ? t('audio.hlsStream') : t('audio.directPlay') }}
            </span>
            <button
              type="button"
              class="rounded-md border border-[var(--yolk-border)] px-2 py-1 cursor-pointer hover:bg-[var(--yolk-surface)]"
              @click="player.chapterTrackMode = !player.chapterTrackMode"
            >
              {{ player.chapterTrackMode ? t('audio.chapterMode') : t('audio.bookMode') }}
            </button>
            <label class="inline-flex items-center gap-1">
              <span>-{{ player.skipBackwardSeconds }}s</span>
              <select
                v-model.number="player.skipBackwardSeconds"
                class="yolk-input rounded px-1 py-0.5 text-xs"
                aria-label="Skip backward seconds"
              >
                <option v-for="sec in SKIP_INTERVAL_OPTIONS" :key="sec" :value="sec">{{ sec }}s</option>
              </select>
            </label>
            <label class="inline-flex items-center gap-1">
              <span>+{{ player.skipForwardSeconds }}s</span>
              <select
                v-model.number="player.skipForwardSeconds"
                class="yolk-input rounded px-1 py-0.5 text-xs"
                aria-label="Skip forward seconds"
              >
                <option v-for="sec in SKIP_INTERVAL_OPTIONS" :key="sec" :value="sec">{{ sec }}s</option>
              </select>
            </label>
          </div>
        </div>

        <!-- Tab: Chapters -->
        <div v-if="player.drawerTab === 'chapters'" class="grid gap-1 max-h-52 overflow-y-auto">
          <button
            v-for="ch in player.session.chapters"
            :key="ch.id"
            type="button"
            class="flex items-center justify-between rounded-lg px-3 py-1.5 text-left hover:bg-[var(--yolk-surface)] cursor-pointer"
            :style="player.currentChapter?.id === ch.id ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
            @click="player.seekTo(ch.start)"
          >
            <span class="truncate font-medium">{{ ch.title }}</span>
            <span class="font-mono text-xs opacity-75 tabular-nums">{{ formatAudioTime(ch.start, true) }}</span>
          </button>
          <p v-if="!player.session.chapters.length" class="text-xs text-[var(--yolk-fg-muted)] py-2">
            Aucun chapitre détecté.
          </p>
        </div>

        <!-- Tab: Bookmarks -->
        <div v-if="player.drawerTab === 'bookmarks'" class="space-y-2">
          <form v-if="player.session.workId" class="flex gap-2" @submit.prevent="handleAddBookmark">
            <input
              v-model="bookmarkTitle"
              type="text"
              :placeholder="`${t('audio.addBookmark')} @ ${formatAudioTime(player.currentTime, true)}`"
              class="yolk-input flex-1 rounded-lg px-3 py-1.5 text-xs"
            />
            <button
              type="submit"
              class="rounded-lg px-3 py-1.5 text-xs font-medium cursor-pointer"
              :style="{ backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' }"
            >
              <Bookmark class="h-3.5 w-3.5 inline mr-1" />{{ t('audio.addBookmark') }}
            </button>
          </form>
          <div class="grid gap-1 max-h-44 overflow-y-auto">
            <div
              v-for="bm in player.session.bookmarks"
              :key="bm.id"
              class="flex items-center justify-between rounded-lg px-3 py-1.5 hover:bg-[var(--yolk-surface)]"
            >
              <button type="button" class="flex-1 text-left truncate cursor-pointer" @click="player.seekTo(bm.timeSeconds)">
                <span class="font-mono text-xs mr-2 opacity-75">{{ formatAudioTime(bm.timeSeconds, true) }}</span>
                <span class="font-medium">{{ bm.title }}</span>
              </button>
              <button type="button" class="p-1 text-[var(--yolk-fg-muted)] hover:text-red-500 cursor-pointer" @click="player.deleteBookmark(bm.id)">
                <Trash2 class="h-3.5 w-3.5" />
              </button>
            </div>
          </div>
        </div>

        <!-- Tab: Queue -->
        <div v-if="player.drawerTab === 'queue'" class="grid gap-1 max-h-52 overflow-y-auto">
          <button
            v-for="(qItem, idx) in player.queue"
            :key="`${qItem.itemType}-${qItem.itemId}-${idx}`"
            type="button"
            class="flex items-center justify-between rounded-lg px-3 py-1.5 text-left hover:bg-[var(--yolk-surface)] cursor-pointer"
            :style="idx === player.queueIndex ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
            @click="player.playQueueIndex(idx)"
          >
            <span class="truncate">{{ idx + 1 }}. {{ qItem.title }}</span>
            <span class="text-xs opacity-70">{{ qItem.itemType === 'WORK' ? 'Audiobook' : 'Podcast' }}</span>
          </button>
          <p v-if="!player.queue.length" class="text-xs text-[var(--yolk-fg-muted)] py-2">
            File d'attente vide.
          </p>
        </div>

        <!-- Tab: Sleep Timer & Speed 0.5x -> 10.0x -->
        <div v-if="player.drawerTab === 'sleep'" class="grid gap-4 sm:grid-cols-2">
          <div class="space-y-2">
            <div class="text-xs font-semibold uppercase text-[var(--yolk-fg-muted)]">{{ t('audio.sleepTimer') }}</div>
            <div class="flex flex-wrap gap-1.5">
              <button
                v-for="mins in [5, 15, 30, 45, 60, 120]"
                :key="mins"
                type="button"
                class="rounded-md border border-[var(--yolk-border)] px-2 py-1 text-xs cursor-pointer hover:bg-[var(--yolk-surface)]"
                @click="player.setSleepTimerMinutes(mins)"
              >
                {{ mins }}m
              </button>
              <button
                type="button"
                class="rounded-md border border-[var(--yolk-border)] px-2 py-1 text-xs font-medium cursor-pointer"
                :style="player.sleepTimerMode === 'eoc' ? { backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' } : undefined"
                @click="player.setSleepEndOfChapter()"
              >
                {{ t('audio.endOfChapter') }}
              </button>
            </div>
            <div class="flex items-center gap-2 text-xs">
              <input v-model.number="customSleepMinutes" type="number" min="1" max="360" class="yolk-input w-20 rounded px-2 py-1" />
              <button type="button" class="rounded border border-[var(--yolk-border)] px-2 py-1 cursor-pointer" @click="player.setSleepTimerMinutes(customSleepMinutes)">
                Définir (min)
              </button>
              <template v-if="player.sleepTimerMode !== 'off'">
                <button type="button" class="rounded border border-[var(--yolk-border)] px-2 py-1 cursor-pointer" @click="player.adjustSleepTimer(-5)">-5m</button>
                <button type="button" class="rounded border border-[var(--yolk-border)] px-2 py-1 cursor-pointer" @click="player.adjustSleepTimer(5)">+5m</button>
                <button type="button" class="rounded border border-[var(--yolk-border)] px-2 py-1 cursor-pointer" @click="player.adjustSleepTimer(30)">+30m</button>
                <button type="button" class="text-red-500 underline cursor-pointer" @click="player.clearSleepTimer()">Stop</button>
              </template>
            </div>
          </div>

          <div class="space-y-2">
            <div class="flex items-center justify-between text-xs">
              <span class="font-semibold uppercase text-[var(--yolk-fg-muted)]">{{ t('audio.speed') }} ({{ player.playbackRate.toFixed(2) }}x)</span>
              <span class="font-mono text-[var(--yolk-fg-muted)]">
                {{ t('audio.remaining') }}: {{ formatAudioTime(player.remainingBookRealSeconds, true) }}
              </span>
            </div>
            <input
              type="range"
              min="0.5"
              max="10"
              step="0.05"
              :value="player.playbackRate"
              class="w-full"
              @input="player.setSpeed(Number(($event.target as HTMLInputElement).value))"
            />
            <div class="flex flex-wrap gap-1">
              <button
                v-for="sp in SPEED_PRESETS"
                :key="sp"
                type="button"
                class="rounded border border-[var(--yolk-border)] px-1.5 py-0.5 text-[11px] font-mono cursor-pointer"
                :style="Math.abs(player.playbackRate - sp) < 0.01 ? { backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' } : undefined"
                @click="player.setSpeed(sp)"
              >
                {{ sp }}x
              </button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- 3-Layer Progress Bar (Transcoded / Buffered / Played + Chapter Notches + Hover Tooltip) -->
    <div
      class="relative h-2.5 w-full cursor-pointer bg-[var(--yolk-border)] group"
      @mousemove="onBarMove"
      @mouseleave="onBarLeave"
      @click="onBarClick"
    >
      <!-- Layer 1: Transcoded (HLS) -->
      <div
        class="absolute inset-y-0 left-0 bg-emerald-500/20 transition-all"
        :style="{ width: `${player.displayTranscodedPercent}%` }"
      />
      <!-- Layer 2: Buffered -->
      <div
        class="absolute inset-y-0 left-0 bg-emerald-500/40 transition-all"
        :style="{ width: `${player.displayBufferedPercent}%` }"
      />
      <!-- Layer 3: Played -->
      <div
        class="absolute inset-y-0 left-0 transition-all"
        :style="{ width: `${player.displayPlayedPercent}%`, backgroundColor: 'var(--yolk-accent)' }"
      />
      <!-- Chapter Notches -->
      <span
        v-for="ch in player.session.chapters"
        :key="`notch-${ch.id}`"
        v-show="chapterNotchPercent(ch.start) !== null"
        class="absolute top-0 bottom-0 w-0.5 bg-[var(--yolk-surface)]/80 pointer-events-none"
        :style="{ left: `${chapterNotchPercent(ch.start)}%` }"
      />
      <!-- Hover Scrubbing Tooltip -->
      <div
        v-if="hoverRatio !== null"
        class="absolute -top-9 -translate-x-1/2 whitespace-nowrap rounded-md bg-[var(--yolk-fg)] px-2 py-1 text-[11px] font-mono text-[var(--yolk-bg)] shadow pointer-events-none"
        :style="{ left: `${hoverRatio * 100}%` }"
      >
        {{ formatAudioTime(hoverTimeSeconds(), true) }}
        <span v-if="hoverChapterLabel()" class="ml-1 opacity-80">· {{ hoverChapterLabel() }}</span>
      </div>
    </div>

    <!-- Compact Persistent Dock Bar -->
    <div class="max-w-7xl mx-auto flex items-center justify-between gap-3 px-4 py-2">
      <!-- Track & Chapter Info -->
      <div class="flex items-center gap-3 min-w-0 flex-1">
        <img
          v-if="player.session.coverUrl"
          :src="player.session.coverUrl"
          alt=""
          class="h-10 w-10 rounded-lg object-cover shrink-0 bg-[var(--yolk-surface-subtle)]"
        />
        <div class="min-w-0">
          <div class="truncate text-sm font-semibold">{{ player.session.title }}</div>
          <div class="truncate text-xs text-[var(--yolk-fg-muted)] flex items-center gap-1.5">
            <span>{{ player.currentChapter?.title ?? player.session.author ?? '' }}</span>
            <span class="font-mono tabular-nums">
              · {{ formatAudioTime(player.currentTime, true) }} / {{ formatAudioTime(player.duration, true) }}
            </span>
            <span class="hidden lg:inline font-mono tabular-nums opacity-75">
              (-{{ formatAudioTime(player.chapterTrackMode ? player.remainingChapterRealSeconds : player.remainingBookRealSeconds, true) }})
            </span>
          </div>
        </div>
      </div>

      <!-- Playback Controls -->
      <div class="flex items-center gap-1.5 shrink-0">
        <button type="button" class="rounded-lg p-1.5 hover:bg-[var(--yolk-surface-subtle)] cursor-pointer" title="Chapitre précédent" @click="player.previousChapter()">
          <SkipBack class="h-4 w-4" />
        </button>
        <button type="button" class="rounded-lg p-1.5 hover:bg-[var(--yolk-surface-subtle)] cursor-pointer text-xs font-mono" :title="`-${player.skipBackwardSeconds}s`" @click="player.skipBackward()">
          <RotateCcw class="h-4 w-4" />
        </button>
        <button
          type="button"
          class="flex h-9 w-9 items-center justify-center rounded-full shadow cursor-pointer"
          :style="{ backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' }"
          :aria-label="player.playing ? t('audio.pause') : t('audio.play')"
          @click="player.togglePlay()"
        >
          <Pause v-if="player.playing" class="h-4 w-4" />
          <Play v-else class="h-4 w-4 ml-0.5" />
        </button>
        <button type="button" class="rounded-lg p-1.5 hover:bg-[var(--yolk-surface-subtle)] cursor-pointer text-xs font-mono" :title="`+${player.skipForwardSeconds}s`" @click="player.skipForward()">
          <RotateCw class="h-4 w-4" />
        </button>
        <button type="button" class="rounded-lg p-1.5 hover:bg-[var(--yolk-surface-subtle)] cursor-pointer" title="Chapitre suivant" @click="player.nextChapter()">
          <SkipForward class="h-4 w-4" />
        </button>
      </div>

      <!-- Right Tools: Speed badge, Sleep badge, Volume, Cast, Drawer, Close -->
      <div class="flex items-center gap-1.5 shrink-0">
        <button
          type="button"
          class="rounded-md border border-[var(--yolk-border)] px-2 py-1 text-xs font-mono font-medium cursor-pointer hover:bg-[var(--yolk-surface-subtle)]"
          @click="player.drawerOpen = true; player.drawerTab = 'sleep'"
        >
          {{ player.playbackRate.toFixed(2).replace(/\.00$/, '') }}x
        </button>

        <button
          type="button"
          class="hidden sm:inline-flex items-center gap-1 rounded-md border border-[var(--yolk-border)] px-2 py-1 text-xs cursor-pointer"
          :style="player.sleepTimerMode !== 'off' ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
          @click="player.drawerOpen = true; player.drawerTab = 'sleep'"
        >
          <Moon class="h-3.5 w-3.5" />
          <span v-if="player.sleepTimerMode !== 'off'" class="font-mono tabular-nums">
            {{ player.sleepTimerMode === 'eoc' ? 'EoC' : formatAudioTime(player.sleepRemainingSeconds) }}
          </span>
        </button>

        <button
          v-if="player.session.workId"
          type="button"
          class="hidden sm:inline-flex rounded-lg p-1.5 hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
          :title="t('audio.addBookmark')"
          @click="handleAddBookmark"
        >
          <Bookmark class="h-4 w-4" />
        </button>

        <div class="hidden md:flex items-center gap-1">
          <button type="button" class="rounded-lg p-1.5 hover:bg-[var(--yolk-surface-subtle)] cursor-pointer" @click="player.toggleMute()">
            <VolumeX v-if="player.muted || player.volume === 0" class="h-4 w-4" />
            <Volume2 v-else class="h-4 w-4" />
          </button>
          <input
            type="range"
            min="0"
            max="1"
            step="0.05"
            :value="player.muted ? 0 : player.volume"
            class="w-16"
            aria-label="Volume"
            @input="player.setVolume(Number(($event.target as HTMLInputElement).value))"
          />
        </div>

        <button
          v-if="player.chromecastAvailable"
          type="button"
          class="rounded-lg p-1.5 hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
          :title="t('audio.chromecast')"
          @click="requestChromecast"
        >
          <Cast class="h-4 w-4" />
        </button>

        <button
          type="button"
          class="rounded-lg p-1.5 hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
          :title="t('audio.chapters')"
          @click="player.drawerOpen = !player.drawerOpen"
        >
          <ChevronDown v-if="player.drawerOpen" class="h-4 w-4" />
          <ChevronUp v-else class="h-4 w-4" />
        </button>

        <button
          type="button"
          class="rounded-lg p-1.5 text-[var(--yolk-fg-muted)] hover:text-red-500 cursor-pointer"
          :title="t('common.close')"
          @click="player.closeSession(true)"
        >
          <X class="h-4 w-4" />
        </button>
      </div>
    </div>
  </div>
</template>
