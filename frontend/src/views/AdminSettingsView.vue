<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { TabsContent, TabsList, TabsRoot, TabsTrigger } from 'reka-ui';
import {
  Search,
  Key,
  DatabaseBackup,
  Terminal,
  Activity,
  FileSearch,
  ShieldCheck,
  SlidersHorizontal,
  Download,
  RotateCcw,
  Trash2,
  Copy,
  Upload,
} from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YSwitch from '@/components/ui/YSwitch.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest, ApiError } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import { useRealtimeStore } from '@/stores/realtime';
import type {
  ApiKeyView,
  AuditQueryResult,
  BackupListResponse,
  CacheBucketInfo,
  CreatedApiKey,
  DbCheckReport,
  GroupMappingView,
  LogsResponse,
  OidcConfigView,
  OidcDiagnosticResult,
  PurgeCachesResult,
  RolePreset,
  SettingItemView,
  SystemHealthReport,
} from '@/api/types';

const { t } = useI18n();
const toast = useToastStore();
const realtime = useRealtimeStore();

const activeTab = ref('settings');

// 1. Settings
const settingsQuery = ref('');
const settings = ref<SettingItemView[]>([]);
const draftValues = reactive<Record<string, string>>({});
const savingSettings = ref(false);

const filteredSettings = computed(() => {
  const needle = settingsQuery.value.trim().toLowerCase();
  if (!needle) return settings.value;
  return settings.value.filter(
    (s) =>
      s.key.toLowerCase().includes(needle) ||
      s.category.toLowerCase().includes(needle) ||
      s.description.toLowerCase().includes(needle),
  );
});

async function loadSettings(): Promise<void> {
  settings.value = await apiRequest<SettingItemView[]>('/api/v1/settings');
  for (const s of settings.value) {
    draftValues[s.key] = s.secret ? '' : s.value;
  }
}

async function saveSettings(): Promise<void> {
  savingSettings.value = true;
  try {
    const patch: Record<string, string> = {};
    for (const s of settings.value) {
      const next = draftValues[s.key] ?? '';
      if (s.secret) {
        if (next.trim().length > 0) patch[s.key] = next;
      } else if (next !== s.value) {
        patch[s.key] = next;
      }
    }
    if (Object.keys(patch).length > 0) {
      await apiRequest('/api/v1/settings', { method: 'PATCH', body: patch });
      await loadSettings();
      await loadOidc();
      toast.push(t('common.saved'), 'success');
    }
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  } finally {
    savingSettings.value = false;
  }
}

// 2. OIDC
const oidcConfig = ref<OidcConfigView | null>(null);
const oidcDiag = ref<OidcDiagnosticResult | null>(null);
const testingOidc = ref(false);
const groupMappings = ref<GroupMappingView[]>([]);
const newMapping = reactive({ groupName: '', rolePreset: 'USER' as RolePreset });

async function loadOidc(): Promise<void> {
  const [cfg, maps] = await Promise.all([
    apiRequest<OidcConfigView>('/api/v1/settings/oidc'),
    apiRequest<GroupMappingView[]>('/api/v1/settings/oidc/group-mappings'),
  ]);
  oidcConfig.value = cfg;
  groupMappings.value = maps;
}

async function runOidcTest(): Promise<void> {
  testingOidc.value = true;
  try {
    oidcDiag.value = await apiRequest<OidcDiagnosticResult>('/api/v1/settings/oidc/test', {
      method: 'POST',
      body: { issuerUrl: draftValues['oidc.issuer_url'] || oidcConfig.value?.issuerUrl || '' },
    });
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  } finally {
    testingOidc.value = false;
  }
}

async function addGroupMapping(): Promise<void> {
  if (!newMapping.groupName.trim()) return;
  try {
    await apiRequest('/api/v1/settings/oidc/group-mappings', {
      method: 'POST',
      body: { groupName: newMapping.groupName.trim(), rolePreset: newMapping.rolePreset },
    });
    newMapping.groupName = '';
    await loadOidc();
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  }
}

async function deleteGroupMapping(id: string): Promise<void> {
  await apiRequest(`/api/v1/settings/oidc/group-mappings/${id}`, { method: 'DELETE' });
  await loadOidc();
}

// 3. API Keys
const apiKeys = ref<ApiKeyView[]>([]);
const newKey = reactive({ name: '', description: '' });
const revealedSecret = ref('');

async function loadApiKeys(): Promise<void> {
  apiKeys.value = await apiRequest<ApiKeyView[]>('/api/v1/api-keys');
}

async function createApiKey(): Promise<void> {
  if (!newKey.name.trim()) return;
  try {
    const created = await apiRequest<CreatedApiKey>('/api/v1/api-keys', {
      method: 'POST',
      body: { name: newKey.name.trim(), description: newKey.description.trim() },
    });
    revealedSecret.value = created.rawSecret;
    newKey.name = '';
    newKey.description = '';
    await loadApiKeys();
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  }
}

async function toggleApiKey(k: ApiKeyView, active: boolean): Promise<void> {
  await apiRequest(`/api/v1/api-keys/${k.id}`, { method: 'PATCH', body: { active } });
  await loadApiKeys();
}

async function deleteApiKey(id: string): Promise<void> {
  await apiRequest(`/api/v1/api-keys/${id}`, { method: 'DELETE' });
  await loadApiKeys();
}

async function copySecret(): Promise<void> {
  await navigator.clipboard?.writeText(revealedSecret.value);
  toast.push(t('common.copied'), 'success');
}

// 4. Backups
const backups = ref<BackupListResponse>({ restorePending: false, items: [] });
const backupLabel = ref('');
const creatingBackup = ref(false);

async function loadBackups(): Promise<void> {
  backups.value = await apiRequest<BackupListResponse>('/api/v1/system/backups');
}

async function createBackup(): Promise<void> {
  creatingBackup.value = true;
  try {
    await apiRequest('/api/v1/system/backups', {
      method: 'POST',
      body: { label: backupLabel.value.trim() || 'manual' },
    });
    backupLabel.value = '';
    await loadBackups();
    toast.push(t('common.saved'), 'success');
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  } finally {
    creatingBackup.value = false;
  }
}

async function uploadBackup(event: Event): Promise<void> {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) return;
  const form = new FormData();
  form.append('file', file);
  try {
    await apiRequest('/api/v1/system/backups/upload', { method: 'POST', body: form });
    await loadBackups();
    toast.push(t('common.saved'), 'success');
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  } finally {
    input.value = '';
  }
}

async function stageRestore(fileName: string): Promise<void> {
  if (!window.confirm(t('admin.backups.confirmRestore'))) return;
  try {
    await apiRequest(`/api/v1/system/backups/${encodeURIComponent(fileName)}/restore`, {
      method: 'POST',
      headers: { 'X-Confirm-Restore': 'true' },
    });
    await loadBackups();
    toast.push(t('admin.backups.restoreStaged'), 'warning', 6000);
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  }
}

async function deleteBackup(fileName: string): Promise<void> {
  await apiRequest(`/api/v1/system/backups/${encodeURIComponent(fileName)}`, { method: 'DELETE' });
  await loadBackups();
}

// 5. Logs
const currentLogLevel = ref('INFO');
const logFilter = ref('');
const logLevels = ['TRACE', 'DEBUG', 'INFO', 'WARN', 'ERROR'];

async function loadLogs(): Promise<void> {
  const res = await apiRequest<LogsResponse>('/api/v1/system/logs?level=TRACE&limit=200');
  currentLogLevel.value = res.currentLevel;
  realtime.seedLogs(res.items);
}

async function changeLogLevel(level: string): Promise<void> {
  const res = await apiRequest<{ level: string }>('/api/v1/system/logs/level', {
    method: 'PUT',
    body: { level },
  });
  currentLogLevel.value = res.level;
  toast.push(`Log level → ${res.level}`, 'info');
}

const filteredLogs = computed(() => {
  const needle = logFilter.value.trim().toLowerCase();
  if (!needle) return realtime.liveLogs;
  return realtime.liveLogs.filter(
    (l) =>
      l.message.toLowerCase().includes(needle) ||
      l.logger.toLowerCase().includes(needle) ||
      l.level.toLowerCase().includes(needle),
  );
});

// 6. Health, DB Check & Selective Caches
const health = ref<SystemHealthReport | null>(null);
const dbCheck = ref<DbCheckReport | null>(null);
const checkingDb = ref(false);
const cacheBuckets = ref<CacheBucketInfo[]>([]);
const purgingCache = ref<string | null>(null);

async function loadHealth(): Promise<void> {
  const [h, caches] = await Promise.all([
    apiRequest<SystemHealthReport>('/api/v1/system/health'),
    apiRequest<CacheBucketInfo[]>('/api/v1/system/caches').catch(() => []),
  ]);
  health.value = h;
  cacheBuckets.value = caches;
}

async function purgeCaches(categories: string[]): Promise<void> {
  const key = categories.join(',');
  purgingCache.value = key;
  try {
    const res = await apiRequest<PurgeCachesResult>('/api/v1/system/caches/purge', {
      method: 'POST',
      body: { categories },
    });
    toast.push(`Purge effectuée : ${res.itemsRemoved} élément(s) (${formatBytes(res.bytesFreed)})`, 'success');
    cacheBuckets.value = await apiRequest<CacheBucketInfo[]>('/api/v1/system/caches').catch(() => []);
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  } finally {
    purgingCache.value = null;
  }
}

async function runDbCheck(): Promise<void> {
  checkingDb.value = true;
  try {
    dbCheck.value = await apiRequest<DbCheckReport>('/api/v1/system/db-check');
  } finally {
    checkingDb.value = false;
  }
}

// 7. Audit
const auditQuery = ref('');
const auditResult = ref<AuditQueryResult>({ items: [], total: 0 });

async function loadAudit(): Promise<void> {
  const qs = auditQuery.value.trim() ? `?query=${encodeURIComponent(auditQuery.value.trim())}&limit=50` : '?limit=50';
  auditResult.value = await apiRequest<AuditQueryResult>(`/api/v1/audit-logs${qs}`);
}

watch(activeTab, (tab) => {
  if (tab === 'oidc') void loadOidc();
  if (tab === 'apiKeys') void loadApiKeys();
  if (tab === 'backups') void loadBackups();
  if (tab === 'logs') void loadLogs();
  if (tab === 'health') void loadHealth();
  if (tab === 'audit') void loadAudit();
});

onMounted(async () => {
  try {
    await loadSettings();
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  }
});

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B';
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB'];
  const idx = Math.min(units.length - 1, Math.floor(Math.log(bytes) / Math.log(1024)));
  return `${(bytes / Math.pow(1024, idx)).toFixed(idx === 0 ? 0 : 1)} ${units[idx]}`;
}
</script>

<template>
  <div class="space-y-6">
    <h1 class="text-2xl font-semibold tracking-tight">{{ t('admin.title') }}</h1>

    <TabsRoot v-model="activeTab" class="space-y-5">
      <TabsList class="flex flex-wrap gap-1 border-b border-[var(--yolk-border)] pb-2">
        <TabsTrigger
          v-for="tab in [
            { id: 'settings', icon: SlidersHorizontal, label: t('admin.tabs.settings') },
            { id: 'oidc', icon: ShieldCheck, label: t('admin.tabs.oidc') },
            { id: 'apiKeys', icon: Key, label: t('admin.tabs.apiKeys') },
            { id: 'backups', icon: DatabaseBackup, label: t('admin.tabs.backups') },
            { id: 'logs', icon: Terminal, label: t('admin.tabs.logs') },
            { id: 'health', icon: Activity, label: t('admin.tabs.health') },
            { id: 'audit', icon: FileSearch, label: t('admin.tabs.audit') },
          ]"
          :key="tab.id"
          :value="tab.id"
          class="inline-flex items-center gap-2 rounded-lg px-3 py-1.5 text-sm font-medium transition-colors cursor-pointer"
          :style="
            activeTab === tab.id
              ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }
              : { color: 'var(--yolk-fg-muted)' }
          "
        >
          <component :is="tab.icon" class="h-4 w-4" />
          {{ tab.label }}
        </TabsTrigger>
      </TabsList>

      <!-- 1. Searchable Settings -->
      <TabsContent value="settings" class="space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-3">
          <div class="relative flex-1 min-w-[240px]">
            <Search class="pointer-events-none absolute left-3 top-2.5 h-4 w-4 text-[var(--yolk-fg-muted)]" />
            <input
              v-model="settingsQuery"
              type="search"
              :placeholder="t('admin.searchSettings')"
              class="yolk-input w-full rounded-lg py-2 pl-9 pr-3 text-sm"
            />
          </div>
          <YButton :loading="savingSettings" @click="saveSettings">{{ t('common.save') }}</YButton>
        </div>

        <div class="rounded-xl yolk-surface divide-y divide-[var(--yolk-border)]">
          <div
            v-for="s in filteredSettings"
            :key="s.key"
            class="flex flex-col sm:flex-row sm:items-center justify-between gap-3 p-4"
          >
            <div class="min-w-0">
              <div class="flex items-center gap-2">
                <code class="text-xs font-semibold text-[var(--yolk-fg)]">{{ s.key }}</code>
                <YBadge tone="neutral">{{ s.category }}</YBadge>
              </div>
              <p class="mt-0.5 text-xs text-[var(--yolk-fg-muted)]">{{ s.description }}</p>
            </div>
            <div class="sm:w-72 shrink-0 flex justify-end">
              <YSwitch
                v-if="s.type === 'BOOLEAN'"
                :model-value="draftValues[s.key] === 'true'"
                :aria-label="s.key"
                @update:model-value="draftValues[s.key] = $event ? 'true' : 'false'"
              />
              <select
                v-else-if="s.type === 'ENUM'"
                v-model="draftValues[s.key]"
                class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm"
              >
                <option v-for="opt in s.allowedValues" :key="opt" :value="opt">{{ opt }}</option>
              </select>
              <input
                v-else-if="s.type === 'INTEGER'"
                v-model="draftValues[s.key]"
                type="number"
                :min="s.minValue ?? undefined"
                :max="s.maxValue ?? undefined"
                class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm tabular-nums"
              />
              <input
                v-else-if="s.secret"
                v-model="draftValues[s.key]"
                type="password"
                :placeholder="s.hasValue ? '•••••••• (unchanged)' : 'Set secret…'"
                class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm"
              />
              <input
                v-else
                v-model="draftValues[s.key]"
                type="text"
                class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm"
              />
            </div>
          </div>
        </div>
      </TabsContent>

      <!-- 2. OIDC & Group Mappings -->
      <TabsContent value="oidc" class="space-y-5">
        <div
          v-if="oidcConfig?.forceDisableEnvActive"
          class="rounded-xl border px-4 py-3 text-sm"
          :style="{
            backgroundColor: 'var(--yolk-warning-bg)',
            color: 'var(--yolk-warning-text)',
            borderColor: 'var(--yolk-warning-text)',
          }"
        >
          {{ t('admin.oidc.emergencyOverride') }}
        </div>

        <div class="rounded-xl yolk-surface p-5 space-y-4">
          <div class="flex flex-wrap items-center justify-between gap-3">
            <div>
              <h2 class="text-base font-semibold">OpenID Connect (PKCE S256)</h2>
              <p class="text-xs text-[var(--yolk-fg-muted)]">
                Issuer: <span class="font-mono">{{ oidcConfig?.issuerUrl || '—' }}</span> · Client ID:
                <span class="font-mono">{{ oidcConfig?.clientId || '—' }}</span>
              </p>
            </div>
            <YButton variant="secondary" :loading="testingOidc" @click="runOidcTest">
              {{ t('admin.oidc.testButton') }}
            </YButton>
          </div>

          <div
            v-if="oidcDiag"
            class="rounded-lg p-3 text-xs space-y-1 font-mono"
            :style="
              oidcDiag.ok
                ? { backgroundColor: 'var(--yolk-success-bg)', color: 'var(--yolk-success-text)' }
                : { backgroundColor: 'var(--yolk-danger-bg)', color: 'var(--yolk-danger-text)' }
            "
          >
            <div class="font-sans font-medium text-sm">
              {{
                oidcDiag.ok
                  ? t('admin.oidc.testSuccess', { count: oidcDiag.jwkKeyCount })
                  : `${t('admin.oidc.testFailed')}: ${oidcDiag.error}`
              }}
            </div>
            <div v-if="oidcDiag.authorizationEndpoint">auth: {{ oidcDiag.authorizationEndpoint }}</div>
            <div v-if="oidcDiag.tokenEndpoint">token: {{ oidcDiag.tokenEndpoint }}</div>
            <div v-if="oidcDiag.jwksUri">jwks: {{ oidcDiag.jwksUri }}</div>
          </div>
        </div>

        <div class="rounded-xl yolk-surface p-5 space-y-4">
          <h2 class="text-base font-semibold">{{ t('admin.oidc.groupMappings') }}</h2>
          <form class="flex flex-wrap gap-2" @submit.prevent="addGroupMapping">
            <input
              v-model="newMapping.groupName"
              placeholder="OIDC group name (e.g. yolk-admins)"
              class="yolk-input flex-1 min-w-[200px] rounded-lg px-3 py-1.5 text-sm"
            />
            <select v-model="newMapping.rolePreset" class="yolk-input rounded-lg px-3 py-1.5 text-sm">
              <option value="ADMIN">ADMIN</option>
              <option value="USER">USER</option>
              <option value="REQUESTER">REQUESTER</option>
              <option value="GUEST">GUEST</option>
            </select>
            <YButton type="submit" size="sm">{{ t('admin.oidc.addMapping') }}</YButton>
          </form>

          <ul class="divide-y divide-[var(--yolk-border)]">
            <li v-for="m in groupMappings" :key="m.id" class="flex items-center justify-between py-2.5 text-sm">
              <span class="font-mono">{{ m.groupName }}</span>
              <div class="flex items-center gap-2">
                <YBadge tone="accent">{{ m.rolePreset }}</YBadge>
                <YButton variant="ghost" size="sm" @click="deleteGroupMapping(m.id)">
                  <Trash2 class="h-3.5 w-3.5" />
                </YButton>
              </div>
            </li>
          </ul>
        </div>
      </TabsContent>

      <!-- 3. API Keys -->
      <TabsContent value="apiKeys" class="space-y-4">
        <form class="rounded-xl yolk-surface p-4 flex flex-wrap gap-2" @submit.prevent="createApiKey">
          <input
            v-model="newKey.name"
            required
            :placeholder="t('admin.apiKeys.name')"
            class="yolk-input flex-1 min-w-[180px] rounded-lg px-3 py-1.5 text-sm"
          />
          <input
            v-model="newKey.description"
            :placeholder="t('admin.apiKeys.description')"
            class="yolk-input flex-1 min-w-[180px] rounded-lg px-3 py-1.5 text-sm"
          />
          <YButton type="submit">{{ t('admin.apiKeys.create') }}</YButton>
        </form>

        <div
          v-if="revealedSecret"
          class="rounded-xl border p-4 space-y-2"
          :style="{
            backgroundColor: 'var(--yolk-warning-bg)',
            color: 'var(--yolk-warning-text)',
            borderColor: 'var(--yolk-warning-text)',
          }"
        >
          <div class="text-sm font-medium">{{ t('admin.apiKeys.secretOnce') }}</div>
          <div class="flex items-center gap-2">
            <code class="flex-1 break-all rounded bg-black/10 px-2.5 py-1.5 text-xs">{{ revealedSecret }}</code>
            <YButton variant="secondary" size="sm" @click="copySecret">
              <Copy class="h-3.5 w-3.5" />
              {{ t('common.copy') }}
            </YButton>
          </div>
        </div>

        <div class="rounded-xl yolk-surface divide-y divide-[var(--yolk-border)]">
          <div v-if="apiKeys.length === 0" class="p-6 text-center text-sm text-[var(--yolk-fg-muted)]">
            {{ t('admin.apiKeys.empty') }}
          </div>
          <div v-for="k in apiKeys" :key="k.id" class="flex items-center justify-between gap-4 p-4 text-sm">
            <div class="min-w-0">
              <div class="font-medium">{{ k.name }}</div>
              <div class="text-xs font-mono text-[var(--yolk-fg-muted)]">
                {{ k.keyPrefix }}… · {{ k.description || '—' }}
              </div>
            </div>
            <div class="flex items-center gap-3">
              <YSwitch :model-value="k.active" :aria-label="k.name" @update:model-value="toggleApiKey(k, $event)" />
              <YButton variant="ghost" size="sm" @click="deleteApiKey(k.id)">
                <Trash2 class="h-4 w-4 text-[var(--yolk-danger-text)]" />
              </YButton>
            </div>
          </div>
        </div>
      </TabsContent>

      <!-- 4. Backups -->
      <TabsContent value="backups" class="space-y-4">
        <div
          v-if="backups.restorePending"
          class="rounded-xl border px-4 py-3 text-sm"
          :style="{
            backgroundColor: 'var(--yolk-warning-bg)',
            color: 'var(--yolk-warning-text)',
            borderColor: 'var(--yolk-warning-text)',
          }"
        >
          {{ t('dashboard.restorePendingBanner') }}
        </div>

        <div class="rounded-xl yolk-surface p-4 flex flex-wrap items-center gap-2">
          <input
            v-model="backupLabel"
            :placeholder="t('admin.backups.labelPlaceholder')"
            class="yolk-input flex-1 min-w-[200px] rounded-lg px-3 py-1.5 text-sm"
          />
          <YButton :loading="creatingBackup" @click="createBackup">{{ t('admin.backups.create') }}</YButton>
          <label
            class="yolk-btn-secondary inline-flex items-center gap-2 rounded-lg px-4 py-2 text-sm font-medium cursor-pointer"
          >
            <Upload class="h-4 w-4" />
            {{ t('common.upload') }}
            <input type="file" accept=".db" class="hidden" @change="uploadBackup" />
          </label>
        </div>

        <div class="rounded-xl yolk-surface divide-y divide-[var(--yolk-border)]">
          <div v-if="backups.items.length === 0" class="p-6 text-center text-sm text-[var(--yolk-fg-muted)]">
            {{ t('admin.backups.empty') }}
          </div>
          <div
            v-for="b in backups.items"
            :key="b.fileName"
            class="flex flex-wrap items-center justify-between gap-3 p-4 text-sm"
          >
            <div>
              <div class="font-mono text-xs font-medium">{{ b.fileName }}</div>
              <div class="text-xs text-[var(--yolk-fg-muted)] tabular-nums">
                {{ formatBytes(b.sizeBytes) }} · {{ new Date(b.createdAt).toLocaleString() }}
              </div>
            </div>
            <div class="flex items-center gap-1.5">
              <a
                :href="`/api/v1/system/backups/${encodeURIComponent(b.fileName)}/download`"
                class="yolk-btn-secondary inline-flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-medium"
              >
                <Download class="h-3.5 w-3.5" />
                {{ t('common.download') }}
              </a>
              <YButton variant="secondary" size="sm" @click="stageRestore(b.fileName)">
                <RotateCcw class="h-3.5 w-3.5" />
                {{ t('admin.backups.stageRestore') }}
              </YButton>
              <YButton variant="ghost" size="sm" @click="deleteBackup(b.fileName)">
                <Trash2 class="h-3.5 w-3.5 text-[var(--yolk-danger-text)]" />
              </YButton>
            </div>
          </div>
        </div>
      </TabsContent>

      <!-- 5. Live Logs -->
      <TabsContent value="logs" class="space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-3">
          <div class="flex items-center gap-2">
            <label for="log-level-select" class="text-sm font-medium">{{ t('admin.logs.level') }}</label>
            <select
              id="log-level-select"
              :value="currentLogLevel"
              class="yolk-input rounded-lg px-3 py-1.5 text-sm font-mono"
              @change="changeLogLevel(($event.target as HTMLSelectElement).value)"
            >
              <option v-for="lvl in logLevels" :key="lvl" :value="lvl">{{ lvl }}</option>
            </select>
            <YBadge :tone="realtime.connected ? 'success' : 'neutral'">{{ t('admin.logs.liveStream') }}</YBadge>
          </div>
          <input
            v-model="logFilter"
            type="search"
            :placeholder="t('admin.logs.filterPlaceholder')"
            class="yolk-input rounded-lg px-3 py-1.5 text-sm w-64"
          />
        </div>

        <div class="rounded-xl yolk-surface p-3 font-mono text-xs max-h-[520px] overflow-y-auto space-y-1">
          <div v-if="filteredLogs.length === 0" class="py-8 text-center font-sans text-sm text-[var(--yolk-fg-muted)]">
            {{ t('admin.logs.empty') }}
          </div>
          <div v-for="(entry, i) in filteredLogs" :key="i" class="flex gap-2 leading-relaxed border-b border-[var(--yolk-border)]/40 pb-1">
            <span class="shrink-0 text-[var(--yolk-fg-muted)] tabular-nums">{{ entry.timestamp.slice(11, 23) }}</span>
            <span
              class="shrink-0 w-12 font-semibold"
              :style="{
                color:
                  entry.level === 'ERROR'
                    ? 'var(--yolk-danger-text)'
                    : entry.level === 'WARN'
                      ? 'var(--yolk-warning-text)'
                      : 'var(--yolk-accent-text)',
              }"
            >
              {{ entry.level }}
            </span>
            <span class="break-all text-[var(--yolk-fg)]">{{ entry.message }}</span>
          </div>
        </div>
      </TabsContent>

      <!-- 6. Health & DB Check -->
      <TabsContent value="health" class="space-y-4">
        <div class="flex flex-wrap items-center gap-3">
          <YButton :loading="checkingDb" @click="runDbCheck">{{ t('admin.health.runDbCheck') }}</YButton>
          <YButton variant="secondary" @click="loadHealth">{{ t('common.refresh') }}</YButton>
        </div>

        <div v-if="dbCheck" class="rounded-xl yolk-surface p-4 flex flex-wrap gap-3 items-center text-sm">
          <YBadge :tone="dbCheck.integrityOk ? 'success' : 'danger'">
            {{ dbCheck.integrityOk ? t('admin.health.integrityOk') : t('admin.health.integrityFail') }}
          </YBadge>
          <YBadge :tone="dbCheck.foreignKeysOk ? 'success' : 'danger'">
            {{
              dbCheck.foreignKeysOk
                ? t('admin.health.fkOk')
                : t('admin.health.fkFail', { count: dbCheck.foreignKeyViolations.length })
            }}
          </YBadge>
        </div>

        <div v-if="health" class="grid gap-4 md:grid-cols-2">
          <div class="rounded-xl yolk-surface p-4 space-y-2">
            <h3 class="text-sm font-semibold">{{ t('dashboard.binaries') }}</h3>
            <ul class="divide-y divide-[var(--yolk-border)] text-xs">
              <li v-for="bin in health.binaries" :key="bin.name" class="py-2 flex items-center justify-between gap-2">
                <div>
                  <div class="font-mono font-medium">{{ bin.name }}</div>
                  <div v-if="bin.version" class="text-[var(--yolk-fg-muted)] truncate max-w-xs">{{ bin.version }}</div>
                </div>
                <YBadge :tone="bin.available ? 'success' : 'neutral'">
                  {{ bin.available ? 'OK' : 'Missing' }}
                </YBadge>
              </li>
            </ul>
          </div>

          <div class="rounded-xl yolk-surface p-4 space-y-2">
            <h3 class="text-sm font-semibold">{{ t('dashboard.storage') }}</h3>
            <ul class="divide-y divide-[var(--yolk-border)] text-xs tabular-nums">
              <li v-for="d in health.disks" :key="d.name" class="py-2 flex items-center justify-between gap-2">
                <div class="min-w-0">
                  <div class="font-medium">{{ d.name }}</div>
                  <div class="font-mono text-[var(--yolk-fg-muted)] truncate">{{ d.path }}</div>
                </div>
                <YBadge :tone="d.status === 'OK' ? 'success' : d.status === 'WARN' ? 'warning' : 'danger'">
                  {{ d.exists ? `${formatBytes(d.freeBytes)} free` : d.status }}
                </YBadge>
              </li>
            </ul>
          </div>
        </div>

        <!-- Phase 5: Selective Cache Maintenance -->
        <div v-if="cacheBuckets.length" class="rounded-xl yolk-surface p-4 space-y-3">
          <div class="flex flex-wrap items-center justify-between gap-2">
            <h3 class="text-sm font-semibold">{{ t('admin.health.cachesTitle') }}</h3>
            <YButton size="sm" variant="danger" :loading="purgingCache === 'ALL'" @click="purgeCaches(['ALL'])">
              <Trash2 class="h-3.5 w-3.5" />
              {{ t('admin.health.purgeAll') }}
            </YButton>
          </div>
          <ul class="divide-y divide-[var(--yolk-border)] text-xs tabular-nums">
            <li v-for="c in cacheBuckets" :key="c.key" class="py-2.5 flex flex-wrap items-center justify-between gap-2">
              <div class="min-w-0">
                <div class="font-medium">{{ c.label }}</div>
                <div class="font-mono text-[var(--yolk-fg-muted)] truncate">{{ c.location }}</div>
              </div>
              <div class="flex items-center gap-2">
                <YBadge tone="neutral">
                  {{ c.itemCount }} · {{ formatBytes(c.sizeBytes) }}
                </YBadge>
                <YButton size="sm" variant="secondary" :loading="purgingCache === c.key" @click="purgeCaches([c.key])">
                  Purger
                </YButton>
              </div>
            </li>
          </ul>
        </div>
      </TabsContent>

      <!-- 7. Audit Log -->
      <TabsContent value="audit" class="space-y-4">
        <form class="flex gap-2" @submit.prevent="loadAudit">
          <input
            v-model="auditQuery"
            type="search"
            :placeholder="t('admin.audit.searchPlaceholder')"
            class="yolk-input flex-1 rounded-lg px-3 py-2 text-sm"
          />
          <YButton type="submit" variant="secondary">{{ t('common.refresh') }}</YButton>
        </form>

        <div class="rounded-xl yolk-surface overflow-x-auto">
          <table class="w-full text-left text-xs">
            <thead class="border-b border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] uppercase text-[var(--yolk-fg-muted)]">
              <tr>
                <th class="px-3 py-2.5">Time</th>
                <th class="px-3 py-2.5">Action</th>
                <th class="px-3 py-2.5">Actor</th>
                <th class="px-3 py-2.5">Target</th>
                <th class="px-3 py-2.5">IP</th>
              </tr>
            </thead>
            <tbody class="divide-y divide-[var(--yolk-border)] tabular-nums">
              <tr v-if="auditResult.items.length === 0">
                <td colspan="5" class="px-4 py-6 text-center text-sm text-[var(--yolk-fg-muted)]">
                  {{ t('admin.audit.empty') }}
                </td>
              </tr>
              <tr v-for="item in auditResult.items" :key="item.id">
                <td class="px-3 py-2 whitespace-nowrap text-[var(--yolk-fg-muted)]">
                  {{ new Date(item.timestamp).toLocaleString() }}
                </td>
                <td class="px-3 py-2 font-mono font-medium">{{ item.action }}</td>
                <td class="px-3 py-2">{{ item.actorUsername ?? '—' }}</td>
                <td class="px-3 py-2 font-mono text-[var(--yolk-fg-muted)]">
                  {{ item.targetType ? `${item.targetType}:${item.targetId ?? ''}` : '—' }}
                </td>
                <td class="px-3 py-2 font-mono text-[var(--yolk-fg-muted)]">
                  <span>{{ item.ipAddress ?? '—' }}</span>
                  <YBadge v-if="item.countryCode" tone="neutral" class="ml-1.5" :title="item.countryName ?? item.countryCode">
                    {{ item.countryCode }}
                  </YBadge>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </TabsContent>
    </TabsRoot>
  </div>
</template>
