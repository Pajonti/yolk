<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  BarChart3,
  Flame,
  Target,
  Share2,
  Download,
  RefreshCw,
  ShieldAlert,
  Sparkles,
  Clock,
  BookOpen,
} from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest } from '@/api/client';
import { useAuthStore } from '@/stores/auth';
import { useToastStore } from '@/stores/toast';
import type { AdminAnalyticsView, PersonalAnalyticsView, YearInReviewView } from '@/api/types';

const { t } = useI18n();
const auth = useAuthStore();
const toast = useToastStore();

const currentYear = new Date().getFullYear();
const selectedYear = ref(currentYear);
const activeTab = ref<'personal' | 'year' | 'admin'>('personal');
const loading = ref(false);

const personal = ref<PersonalAnalyticsView | null>(null);
const yearReview = ref<YearInReviewView | null>(null);
const adminData = ref<AdminAnalyticsView | null>(null);
const pngVariant = ref<'emerald' | 'editorial' | 'midnight'>('emerald');
const savingGoal = ref(false);

const goalForm = reactive({
  targetBooks: 12,
  targetHours: 60,
  targetPages: 4000,
});

const canSeeAdmin = computed(() => auth.isAdmin || auth.hasPermission('CAN_VIEW_LIBRARY_STATS'));
const yearCardUrl = computed(
  () => `/api/v1/analytics/year-in-review/${selectedYear.value}/card.png?variant=${pngVariant.value}`,
);

async function loadAll(): Promise<void> {
  loading.value = true;
  try {
    const [p, y] = await Promise.all([
      apiRequest<PersonalAnalyticsView>(`/api/v1/analytics/personal?year=${selectedYear.value}`),
      apiRequest<YearInReviewView>(`/api/v1/analytics/year-in-review/${selectedYear.value}`),
    ]);
    personal.value = p;
    yearReview.value = y;
    goalForm.targetBooks = p.goal.targetBooks || 12;
    goalForm.targetHours = p.goal.targetHours || 60;
    goalForm.targetPages = p.goal.targetPages || 4000;
    if (canSeeAdmin.value) {
      adminData.value = await apiRequest<AdminAnalyticsView>('/api/v1/analytics/admin');
    }
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur chargement analytique', 'danger');
  } finally {
    loading.value = false;
  }
}

async function saveGoal(): Promise<void> {
  savingGoal.value = true;
  try {
    const updated = await apiRequest(`/api/v1/analytics/goals/${selectedYear.value}`, {
      method: 'PUT',
      body: {
        targetBooks: Number(goalForm.targetBooks) || 0,
        targetHours: Number(goalForm.targetHours) || 0,
        targetPages: Number(goalForm.targetPages) || 0,
      },
    });
    if (personal.value) {
      personal.value = { ...personal.value, goal: updated as PersonalAnalyticsView['goal'] };
    }
    toast.push(t('common.saved'), 'success');
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur sauvegarde objectif', 'danger');
  } finally {
    savingGoal.value = false;
  }
}

async function shareYearCard(): Promise<void> {
  try {
    if (typeof navigator !== 'undefined' && 'share' in navigator) {
      const resp = await fetch(yearCardUrl.value);
      const blob = await resp.blob();
      const file = new File([blob], `yolk-${selectedYear.value}-${pngVariant.value}.png`, { type: 'image/png' });
      await navigator.share({ title: `Yolk Year in Review ${selectedYear.value}`, files: [file] });
      return;
    }
  } catch {
    // Fallback to direct download
  }
  const a = document.createElement('a');
  a.href = yearCardUrl.value;
  a.download = `yolk-year-in-review-${selectedYear.value}-${pngVariant.value}.png`;
  a.click();
}

// Native 8-axis Reading DNA SVG Radar polygon geometry
const radarAxes = computed(() => {
  const dna = personal.value?.readingDna;
  if (!dna) return [];
  const items = [
    { key: 'Rythme', val: dna.pace },
    { key: 'Régularité', val: dna.consistency },
    { key: 'Genres', val: dna.genreDiversity },
    { key: 'Complétion', val: dna.completionRate },
    { key: 'Mix Audio', val: dna.audioMix },
    { key: 'Nocturne', val: dna.nightOwl },
    { key: 'Ordre Séries', val: dna.seriesOrderScore },
    { key: 'Profondeur', val: dna.deepReader },
  ];
  const cx = 150;
  const cy = 150;
  const maxR = 104;
  return items.map((item, idx) => {
    const angle = (Math.PI * 2 * idx) / items.length - Math.PI / 2;
    const r = (Math.max(5, Math.min(100, item.val)) / 100) * maxR;
    return {
      ...item,
      x: cx + Math.cos(angle) * r,
      y: cy + Math.sin(angle) * r,
      lx: cx + Math.cos(angle) * (maxR + 24),
      ly: cy + Math.sin(angle) * (maxR + 20),
      ox: cx + Math.cos(angle) * maxR,
      oy: cy + Math.sin(angle) * maxR,
    };
  });
});

const radarPolygonPoints = computed(() => radarAxes.value.map((p) => `${p.x.toFixed(1)},${p.y.toFixed(1)}`).join(' '));

// Group 364 heatmap days into 52 columns of 7 rows
const heatmapWeeks = computed(() => {
  const days = personal.value?.heatmap52Weeks ?? [];
  const weeks: typeof days[] = [];
  for (let i = 0; i < days.length; i += 7) {
    weeks.push(days.slice(i, i + 7));
  }
  return weeks;
});

const maxHourMinutes = computed(() => Math.max(1, ...(personal.value?.circadian24h.map((h) => h.minutes) ?? [1])));
const maxGrowthTotal = computed(() => Math.max(1, ...(adminData.value?.catalogGrowth24m.map((g) => g.cumulativeTotal) ?? [1])));

function heatmapColor(intensity: number): string {
  switch (intensity) {
    case 1:
      return 'color-mix(in srgb, var(--yolk-accent) 28%, var(--yolk-surface-subtle))';
    case 2:
      return 'color-mix(in srgb, var(--yolk-accent) 52%, var(--yolk-surface-subtle))';
    case 3:
      return 'color-mix(in srgb, var(--yolk-accent) 78%, var(--yolk-surface-subtle))';
    case 4:
      return 'var(--yolk-accent)';
    default:
      return 'var(--yolk-surface-subtle)';
  }
}

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KiB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MiB`;
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GiB`;
}

watch(selectedYear, () => void loadAll());
onMounted(() => void loadAll());
</script>

<template>
  <div class="space-y-6">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="text-2xl font-semibold tracking-tight flex items-center gap-2">
          <BarChart3 class="h-6 w-6" :style="{ color: 'var(--yolk-accent-text)' }" />
          {{ t('analytics.title') }}
        </h1>
        <p class="text-sm text-[var(--yolk-fg-muted)]">{{ t('analytics.subtitle') }}</p>
      </div>
      <div class="flex items-center gap-2">
        <select v-model.number="selectedYear" class="yolk-input rounded-lg px-3 py-1.5 text-sm font-mono tabular-nums">
          <option v-for="y in [currentYear, currentYear - 1, currentYear - 2]" :key="y" :value="y">{{ y }}</option>
        </select>
        <YButton variant="secondary" :loading="loading" @click="loadAll">
          <RefreshCw class="h-4 w-4" />
          {{ t('common.refresh') }}
        </YButton>
      </div>
    </div>

    <!-- Tabs -->
    <div class="flex flex-wrap gap-2 border-b border-[var(--yolk-border)] pb-2">
      <button
        type="button"
        class="rounded-lg px-3 py-1.5 text-sm font-medium cursor-pointer transition-colors"
        :style="activeTab === 'personal' ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
        @click="activeTab = 'personal'"
      >
        {{ t('analytics.tabPersonal') }}
      </button>
      <button
        type="button"
        class="rounded-lg px-3 py-1.5 text-sm font-medium cursor-pointer transition-colors"
        :style="activeTab === 'year' ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
        @click="activeTab = 'year'"
      >
        <Sparkles class="h-3.5 w-3.5 inline mr-1" />
        {{ t('analytics.tabYearInReview') }}
      </button>
      <button
        v-if="canSeeAdmin"
        type="button"
        class="rounded-lg px-3 py-1.5 text-sm font-medium cursor-pointer transition-colors"
        :style="activeTab === 'admin' ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
        @click="activeTab = 'admin'"
      >
        {{ t('analytics.tabAdmin') }}
      </button>
    </div>

    <!-- 1. PERSONAL ANALYTICS -->
    <div v-if="activeTab === 'personal' && personal" class="space-y-6">
      <!-- KPI Row -->
      <div class="grid gap-4 sm:grid-cols-2 lg:grid-cols-5">
        <div class="rounded-xl yolk-surface p-4">
          <div class="text-xs text-[var(--yolk-fg-muted)]">Livres terminés ({{ personal.year }})</div>
          <div class="mt-1 text-2xl font-semibold tabular-nums">{{ personal.booksFinishedYear }}</div>
          <div class="text-[11px] text-[var(--yolk-fg-muted)]">Total : {{ personal.booksFinishedTotal }} · En cours : {{ personal.booksReading }}</div>
        </div>
        <div class="rounded-xl yolk-surface p-4">
          <div class="text-xs text-[var(--yolk-fg-muted)]">Heures consommées</div>
          <div class="mt-1 text-2xl font-semibold tabular-nums">{{ personal.totalHoursYear }} h</div>
          <div class="text-[11px] text-[var(--yolk-fg-muted)] tabular-nums">{{ personal.totalPagesYear }} pages</div>
        </div>
        <div class="rounded-xl yolk-surface p-4">
          <div class="text-xs text-[var(--yolk-fg-muted)] flex items-center gap-1"><Flame class="h-3.5 w-3.5" /> Série active</div>
          <div class="mt-1 text-2xl font-semibold tabular-nums">{{ personal.currentStreakDays }} j</div>
          <div class="text-[11px] text-[var(--yolk-fg-muted)]">Record : {{ personal.longestStreakDays }} j</div>
        </div>
        <div class="rounded-xl yolk-surface p-4">
          <div class="text-xs text-[var(--yolk-fg-muted)]">Pile à lire (TBR)</div>
          <div class="mt-1 text-2xl font-semibold tabular-nums">{{ personal.tbrCount }}</div>
          <div class="text-[11px] text-[var(--yolk-fg-muted)]">
            {{ personal.tbrEstimatedMonths > 0 ? `≈ ${personal.tbrEstimatedMonths} mois` : 'Estimation au fil des lectures' }}
          </div>
        </div>
        <div class="rounded-xl yolk-surface p-4">
          <div class="text-xs text-[var(--yolk-fg-muted)]">Note moyenne / Drop-Off</div>
          <div class="mt-1 text-2xl font-semibold tabular-nums">{{ personal.avgRating }} ★</div>
          <div class="text-[11px] text-[var(--yolk-fg-muted)]">Abandons : {{ personal.abandonedCount }} ({{ personal.avgDropOffPercent }}%)</div>
        </div>
      </div>

      <!-- Annual Reading Goal & Pace -->
      <section class="rounded-xl yolk-surface p-5 space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <h2 class="text-sm font-semibold flex items-center gap-2">
            <Target class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
            Objectifs annuels {{ personal.year }}
          </h2>
          <YBadge :tone="personal.goal.paceStatus === 'AHEAD' ? 'success' : personal.goal.paceStatus === 'BEHIND' ? 'warning' : 'neutral'">
            {{ personal.goal.paceStatus }} ({{ personal.goal.booksPaceDelta >= 0 ? '+' : '' }}{{ personal.goal.booksPaceDelta }} livres)
          </YBadge>
        </div>
        <div class="grid gap-4 md:grid-cols-3">
          <div class="space-y-1.5">
            <div class="flex justify-between text-xs">
              <span>Livres</span>
              <span class="font-mono tabular-nums">{{ personal.goal.actualBooks }} / {{ personal.goal.targetBooks }}</span>
            </div>
            <div class="h-2 rounded-full bg-[var(--yolk-surface-subtle)] overflow-hidden">
              <div
                class="h-full rounded-full"
                :style="{
                  width: `${Math.min(100, personal.goal.targetBooks ? (personal.goal.actualBooks / personal.goal.targetBooks) * 100 : 0)}%`,
                  backgroundColor: 'var(--yolk-accent)',
                }"
              />
            </div>
          </div>
          <div class="space-y-1.5">
            <div class="flex justify-between text-xs">
              <span>Heures</span>
              <span class="font-mono tabular-nums">{{ personal.goal.actualHours }} / {{ personal.goal.targetHours }} h</span>
            </div>
            <div class="h-2 rounded-full bg-[var(--yolk-surface-subtle)] overflow-hidden">
              <div
                class="h-full rounded-full"
                :style="{
                  width: `${Math.min(100, personal.goal.targetHours ? (personal.goal.actualHours / personal.goal.targetHours) * 100 : 0)}%`,
                  backgroundColor: 'var(--yolk-accent)',
                }"
              />
            </div>
          </div>
          <div class="space-y-1.5">
            <div class="flex justify-between text-xs">
              <span>Pages</span>
              <span class="font-mono tabular-nums">{{ personal.goal.actualPages }} / {{ personal.goal.targetPages }}</span>
            </div>
            <div class="h-2 rounded-full bg-[var(--yolk-surface-subtle)] overflow-hidden">
              <div
                class="h-full rounded-full"
                :style="{
                  width: `${Math.min(100, personal.goal.targetPages ? (personal.goal.actualPages / personal.goal.targetPages) * 100 : 0)}%`,
                  backgroundColor: 'var(--yolk-accent)',
                }"
              />
            </div>
          </div>
        </div>
        <form class="flex flex-wrap items-end gap-3 pt-2 border-t border-[var(--yolk-border)] text-xs" @submit.prevent="saveGoal">
          <label class="space-y-1">
            <span class="block text-[var(--yolk-fg-muted)]">Cible livres</span>
            <input v-model.number="goalForm.targetBooks" type="number" min="0" class="yolk-input w-24 rounded-lg px-2.5 py-1.5" />
          </label>
          <label class="space-y-1">
            <span class="block text-[var(--yolk-fg-muted)]">Cible heures</span>
            <input v-model.number="goalForm.targetHours" type="number" min="0" class="yolk-input w-24 rounded-lg px-2.5 py-1.5" />
          </label>
          <label class="space-y-1">
            <span class="block text-[var(--yolk-fg-muted)]">Cible pages</span>
            <input v-model.number="goalForm.targetPages" type="number" min="0" class="yolk-input w-28 rounded-lg px-2.5 py-1.5" />
          </label>
          <YButton type="submit" size="sm" :loading="savingGoal">{{ t('common.save') }}</YButton>
        </form>
      </section>

      <!-- 52-Week Activity Heatmap -->
      <section class="rounded-xl yolk-surface p-5 space-y-3">
        <h2 class="text-sm font-semibold">Heatmap d'activité (52 semaines)</h2>
        <div class="overflow-x-auto pb-1">
          <div class="inline-flex gap-1" role="img" aria-label="Heatmap 52 semaines">
            <div v-for="(week, wi) in heatmapWeeks" :key="wi" class="flex flex-col gap-1">
              <div
                v-for="day in week"
                :key="day.dateYmd"
                class="h-3 w-3 rounded-[2px]"
                :style="{ backgroundColor: heatmapColor(day.intensity) }"
                :title="`${day.dateYmd}: ${day.minutes} min (${day.sessions} sessions)`"
              />
            </div>
          </div>
        </div>
      </section>

      <!-- 8-Axis Reading DNA SVG Radar + 24h Circadian Clock -->
      <div class="grid gap-4 lg:grid-cols-2">
        <section class="rounded-xl yolk-surface p-5 space-y-3">
          <div class="flex items-center justify-between">
            <h2 class="text-sm font-semibold">Reading DNA (Radar 8 axes)</h2>
            <YBadge tone="accent">{{ personal.readingDna.archetype }}</YBadge>
          </div>
          <div class="flex flex-col sm:flex-row items-center gap-4">
            <svg viewBox="0 0 300 300" class="w-64 h-64 shrink-0" role="img" aria-label="Reading DNA 8-axis radar">
              <circle cx="150" cy="150" r="104" fill="none" stroke="var(--yolk-border)" stroke-dasharray="3 3" />
              <circle cx="150" cy="150" r="69" fill="none" stroke="var(--yolk-border)" stroke-dasharray="3 3" />
              <circle cx="150" cy="150" r="35" fill="none" stroke="var(--yolk-border)" stroke-dasharray="3 3" />
              <line
                v-for="ax in radarAxes"
                :key="`line-${ax.key}`"
                x1="150"
                y1="150"
                :x2="ax.ox"
                :y2="ax.oy"
                stroke="var(--yolk-border)"
              />
              <polygon
                :points="radarPolygonPoints"
                fill="var(--yolk-accent)"
                fill-opacity="0.26"
                stroke="var(--yolk-accent)"
                stroke-width="2"
              />
              <circle
                v-for="ax in radarAxes"
                :key="`dot-${ax.key}`"
                :cx="ax.x"
                :cy="ax.y"
                r="3.5"
                fill="var(--yolk-accent)"
              />
              <text
                v-for="ax in radarAxes"
                :key="`lbl-${ax.key}`"
                :x="ax.lx"
                :y="ax.ly"
                text-anchor="middle"
                font-size="9.5"
                fill="var(--yolk-fg-muted)"
              >
                {{ ax.key }}
              </text>
            </svg>
            <dl class="grid grid-cols-2 gap-2 text-xs flex-1 w-full">
              <div v-for="ax in radarAxes" :key="`val-${ax.key}`" class="rounded-lg bg-[var(--yolk-surface-subtle)] p-2">
                <dt class="text-[var(--yolk-fg-muted)]">{{ ax.key }}</dt>
                <dd class="font-mono font-semibold tabular-nums">{{ ax.val }} / 100</dd>
              </div>
            </dl>
          </div>
        </section>

        <section class="rounded-xl yolk-surface p-5 space-y-4">
          <h2 class="text-sm font-semibold flex items-center gap-1.5">
            <Clock class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
            Horloge circadienne (24 h UTC)
          </h2>
          <div class="flex items-end gap-1 h-40 pt-4">
            <div
              v-for="b in personal.circadian24h"
              :key="b.hour"
              class="flex-1 flex flex-col items-center gap-1 h-full justify-end"
              :title="`${String(b.hour).padStart(2, '0')}h: ${b.minutes} min`"
            >
              <div
                class="w-full rounded-t"
                :style="{
                  height: `${Math.max(4, Math.round((b.minutes / maxHourMinutes) * 100))}%`,
                  backgroundColor: b.minutes > 0 ? 'var(--yolk-accent)' : 'var(--yolk-surface-subtle)',
                }"
              />
              <span v-if="b.hour % 4 === 0" class="text-[10px] font-mono text-[var(--yolk-fg-muted)]">{{ b.hour }}h</span>
            </div>
          </div>

          <div class="pt-2 border-t border-[var(--yolk-border)] space-y-2">
            <h3 class="text-xs font-semibold">Finish Funnel</h3>
            <div class="grid grid-cols-4 gap-2 text-center text-xs tabular-nums">
              <div class="rounded-lg bg-[var(--yolk-surface-subtle)] p-2">
                <div class="text-[var(--yolk-fg-muted)]">Catalogue</div>
                <div class="font-semibold">{{ personal.finishFunnel.ownedTotal }}</div>
              </div>
              <div class="rounded-lg bg-[var(--yolk-surface-subtle)] p-2">
                <div class="text-[var(--yolk-fg-muted)]">Commencés</div>
                <div class="font-semibold">{{ personal.finishFunnel.startedCount }}</div>
              </div>
              <div class="rounded-lg bg-[var(--yolk-surface-subtle)] p-2">
                <div class="text-[var(--yolk-fg-muted)]">&gt; 50 %</div>
                <div class="font-semibold">{{ personal.finishFunnel.pastHalfwayCount }}</div>
              </div>
              <div class="rounded-lg bg-[var(--yolk-surface-subtle)] p-2">
                <div class="text-[var(--yolk-fg-muted)]">Terminés</div>
                <div class="font-semibold">{{ personal.finishFunnel.finishedCount }} ({{ personal.finishFunnel.completionRatePercent }}%)</div>
              </div>
            </div>
          </div>
        </section>
      </div>
    </div>

    <!-- 2. YEAR IN REVIEW 800x800 PNG -->
    <div v-if="activeTab === 'year' && yearReview" class="grid gap-6 lg:grid-cols-2 items-start">
      <div class="rounded-xl yolk-surface p-5 space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <h2 class="text-base font-semibold">Carte Year-in-Review {{ yearReview.year }} (800×800 PNG)</h2>
          <div class="flex gap-1.5">
            <YButton
              v-for="v in (['emerald', 'editorial', 'midnight'] as const)"
              :key="v"
              size="sm"
              :variant="pngVariant === v ? 'primary' : 'secondary'"
              @click="pngVariant = v"
            >
              {{ v }}
            </YButton>
          </div>
        </div>
        <img
          :src="yearCardUrl"
          :alt="`Yolk Year in Review ${yearReview.year}`"
          class="w-full max-w-[480px] mx-auto rounded-xl border border-[var(--yolk-border)] shadow-sm"
        />
        <div class="flex flex-wrap justify-center gap-2">
          <a
            :href="yearCardUrl"
            :download="`yolk-year-in-review-${yearReview.year}-${pngVariant}.png`"
            class="yolk-btn-secondary inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-sm font-medium"
          >
            <Download class="h-4 w-4" />
            Télécharger PNG 800×800
          </a>
          <YButton @click="shareYearCard">
            <Share2 class="h-4 w-4" />
            Partager (Web Share)
          </YButton>
        </div>
      </div>

      <div class="rounded-xl yolk-surface p-5 space-y-4 text-sm">
        <h3 class="font-semibold flex items-center gap-2">
          <BookOpen class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
          Rétrospective {{ yearReview.year }} · {{ yearReview.dnaArchetype }}
        </h3>
        <div class="grid grid-cols-2 gap-3 tabular-nums">
          <div class="rounded-lg bg-[var(--yolk-surface-subtle)] p-3">
            <div class="text-xs text-[var(--yolk-fg-muted)]">Livres terminés</div>
            <div class="text-xl font-semibold">{{ yearReview.booksFinished }}</div>
          </div>
          <div class="rounded-lg bg-[var(--yolk-surface-subtle)] p-3">
            <div class="text-xs text-[var(--yolk-fg-muted)]">Temps total</div>
            <div class="text-xl font-semibold">{{ yearReview.hoursConsumed }} h</div>
          </div>
          <div class="rounded-lg bg-[var(--yolk-surface-subtle)] p-3">
            <div class="text-xs text-[var(--yolk-fg-muted)]">Pages lues</div>
            <div class="text-xl font-semibold">{{ yearReview.pagesRead }}</div>
          </div>
          <div class="rounded-lg bg-[var(--yolk-surface-subtle)] p-3">
            <div class="text-xs text-[var(--yolk-fg-muted)]">Meilleure série</div>
            <div class="text-xl font-semibold">{{ yearReview.longestStreakDays }} j</div>
          </div>
        </div>
        <div v-if="yearReview.topAuthors.length" class="space-y-1">
          <div class="text-xs font-semibold uppercase text-[var(--yolk-fg-muted)]">Top Auteurs</div>
          <ul class="space-y-1 text-xs">
            <li v-for="a in yearReview.topAuthors" :key="a.label" class="flex justify-between">
              <span>{{ a.label }}</span>
              <span class="font-mono tabular-nums">{{ a.count }}</span>
            </li>
          </ul>
        </div>
        <div v-if="yearReview.topGenres.length" class="space-y-1">
          <div class="text-xs font-semibold uppercase text-[var(--yolk-fg-muted)]">Top Genres</div>
          <div class="flex flex-wrap gap-1.5">
            <YBadge v-for="g in yearReview.topGenres" :key="g.label" tone="accent">{{ g.label }} ({{ g.count }})</YBadge>
          </div>
        </div>
      </div>
    </div>

    <!-- 3. ADMIN ANALYTICS -->
    <div v-if="activeTab === 'admin' && adminData" class="space-y-6">
      <div class="flex justify-end">
        <a
          href="/api/v1/analytics/admin/export.csv"
          download="yolk-analytics.csv"
          class="yolk-btn-secondary inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-sm font-medium"
        >
          <Download class="h-4 w-4" />
          Exporter CSV Admin
        </a>
      </div>

      <div class="grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
        <div class="rounded-xl yolk-surface p-4">
          <div class="text-xs text-[var(--yolk-fg-muted)]">Œuvres actives</div>
          <div class="mt-1 text-2xl font-semibold tabular-nums">{{ adminData.totalWorks }}</div>
        </div>
        <div class="rounded-xl yolk-surface p-4">
          <div class="text-xs text-[var(--yolk-fg-muted)]">Stockage total ({{ adminData.totalFiles }} fichiers)</div>
          <div class="mt-1 text-2xl font-semibold tabular-nums">{{ formatBytes(adminData.totalStorageBytes) }}</div>
        </div>
        <div class="rounded-xl yolk-surface p-4">
          <div class="text-xs text-[var(--yolk-fg-muted)]">Santé métadonnées</div>
          <div class="mt-1 text-2xl font-semibold tabular-nums">{{ adminData.metadataHealth.overallScorePercent }}%</div>
          <div class="text-[11px] text-[var(--yolk-fg-muted)]">
            Sans couv. : {{ adminData.metadataHealth.missingCover }} · Sans ISBN : {{ adminData.metadataHealth.missingIsbn }}
          </div>
        </div>
        <div class="rounded-xl yolk-surface p-4">
          <div class="text-xs text-[var(--yolk-fg-muted)]">Search Success Rate</div>
          <div class="mt-1 text-2xl font-semibold tabular-nums">{{ adminData.searchSuccess.successRatePercent }}%</div>
          <div class="text-[11px] text-[var(--yolk-fg-muted)]">{{ adminData.searchSuccess.totalSearches }} requêtes</div>
        </div>
      </div>

      <!-- 24-Month Catalog Growth -->
      <section class="rounded-xl yolk-surface p-5 space-y-3">
        <h2 class="text-sm font-semibold">Croissance du catalogue (24 mois)</h2>
        <div class="flex items-end gap-1 h-36 pt-3">
          <div
            v-for="pt in adminData.catalogGrowth24m"
            :key="pt.yearMonth"
            class="flex-1 flex flex-col items-center justify-end h-full"
            :title="`${pt.yearMonth}: +${pt.addedCount} (total ${pt.cumulativeTotal})`"
          >
            <div
              class="w-full rounded-t"
              :style="{
                height: `${Math.max(4, Math.round((pt.cumulativeTotal / maxGrowthTotal) * 100))}%`,
                backgroundColor: 'var(--yolk-accent)',
                opacity: 0.85,
              }"
            />
          </div>
        </div>
      </section>

      <!-- Conversion Sankey & Access Channels -->
      <div class="grid gap-4 lg:grid-cols-2">
        <section class="rounded-xl yolk-surface p-5 space-y-3">
          <h2 class="text-sm font-semibold">Flux Sankey des conversions</h2>
          <div v-if="adminData.conversionSankey.length === 0" class="text-xs text-[var(--yolk-fg-muted)]">
            Aucune conversion enregistrée pour l'instant.
          </div>
          <svg v-else :viewBox="`0 0 420 ${Math.max(80, adminData.conversionSankey.length * 44)}`" class="w-full">
            <g v-for="(flow, idx) in adminData.conversionSankey" :key="`${flow.sourceFormat}-${flow.targetFormat}`">
              <rect x="10" :y="idx * 44 + 8" width="90" height="26" rx="6" fill="var(--yolk-surface-subtle)" stroke="var(--yolk-border)" />
              <text x="55" :y="idx * 44 + 25" text-anchor="middle" font-size="11" fill="var(--yolk-fg)">{{ flow.sourceFormat }}</text>
              <path
                :d="`M 100 ${idx * 44 + 21} C 180 ${idx * 44 + 21}, 220 ${idx * 44 + 21}, 300 ${idx * 44 + 21}`"
                fill="none"
                stroke="var(--yolk-accent)"
                :stroke-width="Math.max(3, Math.min(18, flow.totalCount * 3))"
                stroke-opacity="0.55"
              />
              <text x="200" :y="idx * 44 + 14" text-anchor="middle" font-size="10" fill="var(--yolk-fg-muted)">
                {{ flow.completedCount }} OK / {{ flow.failedCount }} err
              </text>
              <rect x="300" :y="idx * 44 + 8" width="110" height="26" rx="6" fill="var(--yolk-accent-tint)" stroke="var(--yolk-accent)" />
              <text x="355" :y="idx * 44 + 25" text-anchor="middle" font-size="11" fill="var(--yolk-accent-text)">{{ flow.targetFormat }}</text>
            </g>
          </svg>
        </section>

        <section class="rounded-xl yolk-surface p-5 space-y-3">
          <h2 class="text-sm font-semibold">Canaux d'accès & Sécurité (30 j)</h2>
          <div class="flex flex-wrap gap-2">
            <YBadge v-for="ch in adminData.accessChannels" :key="ch.channel" tone="neutral">
              {{ ch.channel }}: {{ ch.activeCount }}
            </YBadge>
          </div>
          <div class="pt-3 border-t border-[var(--yolk-border)] flex flex-wrap gap-4 text-xs">
            <div class="flex items-center gap-1.5">
              <ShieldAlert class="h-4 w-4 text-[var(--yolk-danger-text)]" />
              <span>LOGIN_FAILED (30j) : <strong>{{ adminData.security.loginFailed30d }}</strong></span>
            </div>
            <div>LOGIN_SUCCESS (30j) : <strong>{{ adminData.security.loginSuccess30d }}</strong></div>
          </div>
          <div v-if="adminData.storageByFormat.length" class="pt-2 border-t border-[var(--yolk-border)] space-y-1 text-xs">
            <div class="font-semibold text-[var(--yolk-fg-muted)]">Stockage par format</div>
            <div v-for="f in adminData.storageByFormat" :key="f.format" class="flex justify-between font-mono tabular-nums">
              <span>{{ f.format }} ({{ f.fileCount }})</span>
              <span>{{ formatBytes(f.totalBytes) }}</span>
            </div>
          </div>
        </section>
      </div>
    </div>
  </div>
</template>
