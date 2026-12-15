<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { RouterLink } from 'vue-router';
import { useI18n } from 'vue-i18n';
import { CheckCircle2, Circle, Database, HardDrive, Terminal, AlertTriangle, ArrowRight } from 'lucide-vue-next';
import YBadge from '@/components/ui/YBadge.vue';
import { useAuthStore } from '@/stores/auth';
import { apiRequest } from '@/api/client';
import type { BackupListResponse, SystemHealthReport } from '@/api/types';

const { t } = useI18n();
const auth = useAuthStore();

const health = ref<SystemHealthReport | null>(null);
const backupCount = ref(0);
const loading = ref(false);

onMounted(async () => {
  if (!auth.isAdmin) return;
  loading.value = true;
  try {
    const [h, b] = await Promise.all([
      apiRequest<SystemHealthReport>('/api/v1/system/health'),
      apiRequest<BackupListResponse>('/api/v1/system/backups').catch(() => ({ restorePending: false, items: [] })),
    ]);
    health.value = h;
    backupCount.value = b.items.length;
  } catch {
    // Non-fatal on dashboard
  } finally {
    loading.value = false;
  }
});

const checklist = computed(() => [
  {
    id: 'root',
    done: true,
    label: t('dashboard.onboardingSteps.rootCreated'),
    to: { name: 'account' },
  },
  {
    id: 'theme',
    done: Boolean(auth.user?.theme && auth.user.theme !== 'system') || auth.user?.uiFont === 'atkinson',
    label: t('dashboard.onboardingSteps.themeConfigured'),
    to: { name: 'account' },
  },
  {
    id: 'users',
    done: Boolean(auth.status?.oidcEnabled),
    label: t('dashboard.onboardingSteps.oidcOrUsers'),
    to: { name: 'admin-users' },
    adminOnly: true,
  },
  {
    id: 'backup',
    done: backupCount.value > 0,
    label: t('dashboard.onboardingSteps.backupVerified'),
    to: { name: 'admin-settings' },
    adminOnly: true,
  },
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
  <div class="space-y-6">
    <div>
      <h1 class="text-2xl font-semibold tracking-tight">
        {{ t('dashboard.welcome', { name: auth.user?.displayName ?? auth.user?.username }) }}
      </h1>
      <p class="mt-1 text-sm text-[var(--yolk-fg-muted)] max-w-2xl">
        {{ t('dashboard.subtitle') }}
      </p>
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

    <!-- Onboarding checklist -->
    <section class="rounded-xl yolk-surface p-5">
      <h2 class="text-base font-semibold">{{ t('dashboard.onboardingTitle') }}</h2>
      <ul class="mt-3 divide-y divide-[var(--yolk-border)]">
        <li
          v-for="item in checklist.filter((c) => !c.adminOnly || auth.isAdmin)"
          :key="item.id"
          class="flex items-center justify-between gap-4 py-3"
        >
          <span class="flex items-center gap-3 text-sm">
            <CheckCircle2
              v-if="item.done"
              class="h-4 w-4 shrink-0"
              :style="{ color: 'var(--yolk-success-text)' }"
            />
            <Circle v-else class="h-4 w-4 shrink-0 text-[var(--yolk-fg-muted)]" />
            <span :class="item.done ? 'text-[var(--yolk-fg-muted)]' : 'text-[var(--yolk-fg)]'">
              {{ item.label }}
            </span>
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
    <section v-if="auth.isAdmin" class="space-y-4">
      <div class="flex items-center justify-between">
        <h2 class="text-base font-semibold">{{ t('dashboard.healthSummary') }}</h2>
        <YBadge v-if="health" :tone="health.status === 'OK' || health.status === 'UP' ? 'success' : 'warning'">
          {{ health.status }}
        </YBadge>
      </div>

      <div v-if="loading" class="grid gap-4 md:grid-cols-3">
        <div v-for="n in 3" :key="n" class="h-28 rounded-xl yolk-surface animate-pulse" />
      </div>

      <div v-else-if="health" class="grid gap-4 md:grid-cols-3">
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
              <dd class="text-[var(--yolk-fg)]">
                {{ formatBytes(health.heapUsedBytes) }} / {{ formatBytes(health.heapMaxBytes) }}
              </dd>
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
              <YBadge :tone="bin.available ? 'success' : 'neutral'">
                {{ bin.available ? 'OK' : 'N/A' }}
              </YBadge>
            </li>
          </ul>
        </div>
      </div>
    </section>
  </div>
</template>
