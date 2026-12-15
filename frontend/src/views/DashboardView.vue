<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { RouterLink } from 'vue-router';
import { useI18n } from 'vue-i18n';
import {
  CheckCircle2,
  Circle,
  Database,
  HardDrive,
  Terminal,
  AlertTriangle,
  ArrowRight,
  SlidersHorizontal,
  ArrowUp,
  ArrowDown,
  Library,
} from 'lucide-vue-next';
import YBadge from '@/components/ui/YBadge.vue';
import YButton from '@/components/ui/YButton.vue';
import YDialog from '@/components/ui/YDialog.vue';
import WorkCard from '@/components/catalog/WorkCard.vue';
import { useAuthStore } from '@/stores/auth';
import { useToastStore } from '@/stores/toast';
import { apiRequest } from '@/api/client';
import type { BackupListResponse, DashboardResponse, SystemHealthReport } from '@/api/types';

const ALL_RAILS = [
  'continueReading',
  'continueSeries',
  'recentlyAdded',
  'recentlyFinished',
  'randomDiscovery',
] as const;

const { t } = useI18n();
const auth = useAuthStore();
const toast = useToastStore();

const dashboard = ref<DashboardResponse | null>(null);
const health = ref<SystemHealthReport | null>(null);
const backupCount = ref(0);
const loading = ref(false);
const layoutOpen = ref(false);
const draftRails = ref<string[]>([]);

async function loadDashboard(): Promise<void> {
  loading.value = true;
  try {
    const dash = await apiRequest<DashboardResponse>('/api/v1/dashboard').catch(() => null);
    dashboard.value = dash;
    if (dash) draftRails.value = [...dash.layout];

    if (auth.isAdmin) {
      const [h, b] = await Promise.all([
        apiRequest<SystemHealthReport>('/api/v1/system/health').catch(() => null),
        apiRequest<BackupListResponse>('/api/v1/system/backups').catch(() => ({ restorePending: false, items: [] })),
      ]);
      health.value = h;
      backupCount.value = b.items.length;
    }
  } finally {
    loading.value = false;
  }
}

onMounted(() => void loadDashboard());

function toggleRail(id: string): void {
  if (draftRails.value.includes(id)) {
    draftRails.value = draftRails.value.filter((r) => r !== id);
  } else {
    draftRails.value = [...draftRails.value, id];
  }
}

function moveRail(idx: number, delta: number): void {
  const next = [...draftRails.value];
  const target = idx + delta;
  if (target < 0 || target >= next.length) return;
  [next[idx], next[target]] = [next[target]!, next[idx]!];
  draftRails.value = next;
}

async function saveLayout(): Promise<void> {
  const rails = draftRails.value.length ? draftRails.value : [...ALL_RAILS];
  await apiRequest('/api/v1/dashboard/layout', { method: 'PUT', body: { rails } });
  toast.push(t('common.saved'), 'success');
  layoutOpen.value = false;
  await loadDashboard();
}

const checklist = computed(() => [
  { id: 'root', done: true, label: t('dashboard.onboardingSteps.rootCreated'), to: { name: 'account' } },
  {
    id: 'theme',
    done: Boolean(auth.user?.theme && auth.user.theme !== 'system') || auth.user?.uiFont === 'atkinson',
    label: t('dashboard.onboardingSteps.themeConfigured'),
    to: { name: 'account' },
  },
  { id: 'libs', done: (dashboard.value?.totalWorks ?? 0) > 0, label: t('nav.adminLibraries'), to: { name: 'admin-libraries' }, adminOnly: true },
  { id: 'backup', done: backupCount.value > 0, label: t('dashboard.onboardingSteps.backupVerified'), to: { name: 'admin-settings' }, adminOnly: true },
]);

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B';
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB'];
  const idx = Math.min(units.length - 1, Math.floor(Math.log(bytes) / Math.log(1024)));
  return `${(bytes / Math.pow(1024, idx)).toFixed(idx === 0 ? 0 : 1)} ${units[idx]}`;
}

function formatUptime(sec: number): string {
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  const s = sec % 60;
  return h > 0 ? `${h}h ${m}m` : `${m}m ${s}s`;
}
</script>

<template>
  <div class="space-y-8">
    <div class="flex flex-wrap items-end justify-between gap-4">
      <div>
        <h1 class="text-2xl font-semibold tracking-tight">
          {{ t('dashboard.welcome', { name: auth.user?.displayName ?? auth.user?.username }) }}
        </h1>
        <p class="mt-1 text-sm text-[var(--yolk-fg-muted)] tabular-nums">
          {{ t('catalog.totalWorks', { count: dashboard?.totalWorks ?? 0 }) }}
        </p>
      </div>
      <div class="flex items-center gap-2">
        <RouterLink :to="{ name: 'catalog' }">
          <YButton variant="secondary">
            <Library class="h-4 w-4" />
            {{ t('nav.catalog') }}
          </YButton>
        </RouterLink>
        <YButton variant="secondary" @click="layoutOpen = true">
          <SlidersHorizontal class="h-4 w-4" />
          {{ t('dashboard.customizeLayout') }}
        </YButton>
      </div>
    </div>

    <div
      v-if="health?.restorePending"
      class="flex items-center gap-3 rounded-xl border px-4 py-3 text-sm"
      :style="{
        backgroundColor: 'var(--yolk-warning-bg)',
        color: 'var(--yolk-warning-text)',
        borderColor: 'var(--yolk-warning-text)',
      }"
    >
      <AlertTriangle class="h-4 w-4 shrink-0" />
      <span>{{ t('dashboard.restorePendingBanner') }}</span>
    </div>

    <!-- Modular Horizontal Rails -->
    <template v-if="dashboard && dashboard.totalWorks > 0">
      <section
        v-for="rail in dashboard.rails.filter((r) => r.items.length > 0)"
        :key="rail.id"
        class="space-y-3"
      >
        <div class="flex items-center justify-between">
          <h2 class="text-base font-semibold tracking-tight">{{ t(rail.titleKey) }}</h2>
          <RouterLink
            :to="{ name: 'catalog' }"
            class="inline-flex items-center gap-1 text-xs font-medium hover:underline"
            :style="{ color: 'var(--yolk-accent-text)' }"
          >
            {{ t('nav.catalog') }}
            <ArrowRight class="h-3.5 w-3.5" />
          </RouterLink>
        </div>

        <div class="flex gap-4 overflow-x-auto pb-2 snap-x">
          <div
            v-for="work in rail.items"
            :key="work.id"
            class="w-36 sm:w-40 shrink-0 snap-start"
          >
            <WorkCard :work="work" />
          </div>
        </div>
      </section>
    </template>

    <!-- Empty catalog onboarding -->
    <section v-else-if="!loading" class="rounded-xl yolk-surface p-6 space-y-4">
      <div>
        <h2 class="text-base font-semibold">{{ t('dashboard.onboardingTitle') }}</h2>
        <p class="mt-1 text-sm text-[var(--yolk-fg-muted)]">{{ t('dashboard.emptyCatalog') }}</p>
      </div>
      <ul class="divide-y divide-[var(--yolk-border)]">
        <li
          v-for="item in checklist.filter((c) => !c.adminOnly || auth.isAdmin)"
          :key="item.id"
          class="flex items-center justify-between gap-4 py-3"
        >
          <span class="flex items-center gap-3 text-sm">
            <CheckCircle2 v-if="item.done" class="h-4 w-4 shrink-0" :style="{ color: 'var(--yolk-success-text)' }" />
            <Circle v-else class="h-4 w-4 shrink-0 text-[var(--yolk-fg-muted)]" />
            <span :class="item.done ? 'text-[var(--yolk-fg-muted)]' : 'text-[var(--yolk-fg)]'">{{ item.label }}</span>
          </span>
          <RouterLink
            :to="item.to"
            class="inline-flex items-center gap-1 text-xs font-medium hover:underline shrink-0"
            :style="{ color: 'var(--yolk-accent-text)' }"
          >
            <ArrowRight class="h-3.5 w-3.5" />
          </RouterLink>
        </li>
      </ul>
    </section>

    <!-- Admin health summary -->
    <section v-if="auth.isAdmin && health" class="space-y-4 pt-2 border-t border-[var(--yolk-border)]">
      <div class="flex items-center justify-between">
        <h2 class="text-base font-semibold">{{ t('dashboard.healthSummary') }}</h2>
        <YBadge :tone="health.status === 'OK' || health.status === 'UP' ? 'success' : 'warning'">
          {{ health.status }}
        </YBadge>
      </div>
      <div class="grid gap-4 md:grid-cols-3">
        <div class="rounded-xl yolk-surface p-4 space-y-2">
          <div class="flex items-center gap-2 text-sm font-medium">
            <Database class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
            {{ t('dashboard.database') }}
          </div>
          <dl class="text-xs space-y-1 text-[var(--yolk-fg-muted)] tabular-nums">
            <div class="flex justify-between">
              <dt>Journal</dt>
              <dd class="font-mono text-[var(--yolk-fg)]">{{ health.database.journalMode ?? 'wal' }}</dd>
            </div>
            <div class="flex justify-between">
              <dt>Size</dt>
              <dd class="text-[var(--yolk-fg)]">{{ formatBytes(Number(health.database.sizeBytes ?? 0)) }}</dd>
            </div>
            <div class="flex justify-between">
              <dt>{{ t('dashboard.uptime') }}</dt>
              <dd class="text-[var(--yolk-fg)]">{{ formatUptime(health.uptimeSeconds) }}</dd>
            </div>
            <div class="flex justify-between">
              <dt>{{ t('dashboard.heap') }}</dt>
              <dd class="text-[var(--yolk-fg)]">{{ formatBytes(health.heapUsedBytes) }} / {{ formatBytes(health.heapMaxBytes) }}</dd>
            </div>
          </dl>
        </div>

        <div class="rounded-xl yolk-surface p-4 space-y-2">
          <div class="flex items-center gap-2 text-sm font-medium">
            <HardDrive class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
            {{ t('dashboard.storage') }}
          </div>
          <ul class="space-y-1.5 text-xs tabular-nums">
            <li v-for="disk in health.disks" :key="disk.name" class="flex items-center justify-between gap-2">
              <span class="truncate text-[var(--yolk-fg)]">{{ disk.name }}</span>
              <YBadge :tone="disk.status === 'OK' ? 'success' : disk.status === 'WARN' ? 'warning' : 'danger'">
                {{ disk.exists ? formatBytes(disk.freeBytes) : disk.status }}
              </YBadge>
            </li>
          </ul>
        </div>

        <div class="rounded-xl yolk-surface p-4 space-y-2">
          <div class="flex items-center gap-2 text-sm font-medium">
            <Terminal class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
            {{ t('dashboard.binaries') }}
          </div>
          <ul class="space-y-1.5 text-xs">
            <li v-for="bin in health.binaries" :key="bin.name" class="flex items-center justify-between gap-2">
              <span class="font-mono text-[var(--yolk-fg)]">{{ bin.name }}</span>
              <YBadge :tone="bin.available ? 'success' : 'neutral'">{{ bin.available ? 'OK' : 'N/A' }}</YBadge>
            </li>
          </ul>
        </div>
      </div>
    </section>

    <!-- Layout Customizer Modal -->
    <YDialog v-model:open="layoutOpen" :title="t('dashboard.customizeLayout')" max-width-class="max-w-md">
      <div class="space-y-3">
        <div class="space-y-1.5">
          <div
            v-for="(id, idx) in draftRails"
            :key="id"
            class="flex items-center justify-between rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] px-3 py-2 text-sm"
          >
            <span>{{ t(`dashboard.rails.${id}`) }}</span>
            <div class="flex items-center gap-1">
              <button type="button" class="p-1 hover:text-[var(--yolk-accent-text)] cursor-pointer" @click="moveRail(idx, -1)">
                <ArrowUp class="h-3.5 w-3.5" />
              </button>
              <button type="button" class="p-1 hover:text-[var(--yolk-accent-text)] cursor-pointer" @click="moveRail(idx, 1)">
                <ArrowDown class="h-3.5 w-3.5" />
              </button>
              <button type="button" class="ml-1 text-xs text-[var(--yolk-danger-text)] cursor-pointer" @click="toggleRail(id)">
                ×
              </button>
            </div>
          </div>
        </div>

        <div v-if="ALL_RAILS.some((r) => !draftRails.includes(r))" class="space-y-1 pt-2 border-t border-[var(--yolk-border)]">
          <div class="text-xs text-[var(--yolk-fg-muted)]">Rails masqués :</div>
          <div class="flex flex-wrap gap-1.5">
            <button
              v-for="r in ALL_RAILS.filter((id) => !draftRails.includes(id))"
              :key="r"
              type="button"
              class="rounded-md border border-[var(--yolk-border)] px-2.5 py-1 text-xs hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
              @click="toggleRail(r)"
            >
              + {{ t(`dashboard.rails.${r}`) }}
            </button>
          </div>
        </div>

        <div class="flex justify-end gap-2 pt-2">
          <YButton variant="secondary" @click="layoutOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton @click="saveLayout">{{ t('common.save') }}</YButton>
        </div>
      </div>
    </YDialog>
  </div>
</template>
