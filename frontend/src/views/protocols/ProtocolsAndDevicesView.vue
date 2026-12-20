<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import { RouterLink } from 'vue-router';
import { useI18n } from 'vue-i18n';
import {
  Tablet,
  RefreshCw,
  Copy,
  Trash2,
  Download,
  Mail,
  Rss,
  Share2,
  BookCheck,
  QrCode,
  Check,
  X,
  Plus,
  ExternalLink,
  ShieldCheck,
} from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest, ApiError } from '@/api/client';
import { useAuthStore } from '@/stores/auth';
import { useToastStore } from '@/stores/toast';
import type {
  EmailProviderView,
  EreaderDeviceView,
  HardcoverMatchCandidateView,
  HardcoverSettingsView,
  KoboSettingsView,
  ProtocolCredentialView,
  PublicShareView,
  RssFeedView,
  ScheduledAutoSendView,
} from '@/api/types';

const { t } = useI18n();
const auth = useAuthStore();
const toast = useToastStore();

type TabId = 'kobo' | 'koreader' | 'opds' | 'email' | 'hardcover' | 'sharing';
const activeTab = ref<TabId>('kobo');

const origin = computed(() => (typeof window !== 'undefined' ? window.location.origin : ''));

// Kobo Sync state
const kobo = ref<KoboSettingsView | null>(null);
const koboLoading = ref(false);

// Protocol credentials (OPDS, KOMGA, KOREADER)
const credentials = ref<ProtocolCredentialView[]>([]);
const newCred = reactive({
  protocol: 'OPDS' as 'OPDS' | 'KOMGA' | 'KOREADER',
  username: '',
  password: '',
  opdsSortOrder: 'added_desc',
  opdsMenu: [
    'recent', 'popular', 'top_rated', 'random', 'libraries',
    'authors', 'series', 'genres', 'tags', 'languages', 'formats', 'shelves', 'magic_shelves',
  ],
});

const OPDS_SORTS = [
  { value: 'added_desc', label: 'Ajouts récents' },
  { value: 'added_asc', label: 'Ajouts anciens' },
  { value: 'title_asc', label: 'Titre A→Z' },
  { value: 'title_desc', label: 'Titre Z→A' },
  { value: 'author_asc', label: 'Auteur A→Z' },
  { value: 'author_desc', label: 'Auteur Z→A' },
  { value: 'published_desc', label: 'Publication récente' },
  { value: 'published_asc', label: 'Publication ancienne' },
  { value: 'rating_desc', label: 'Mieux notés' },
];

const OPDS_MENU_KEYS = [
  'recent', 'popular', 'top_rated', 'random', 'libraries',
  'authors', 'series', 'genres', 'tags', 'languages', 'formats', 'shelves', 'magic_shelves',
];

// Send-to-eReader state
const providers = ref<EmailProviderView[]>([]);
const devices = ref<EreaderDeviceView[]>([]);
const autoSends = ref<ScheduledAutoSendView[]>([]);
const newProvider = reactive({
  name: '',
  providerType: 'SMTP',
  host: '',
  port: 587,
  username: '',
  passwordOrToken: '',
  fromAddress: '',
  useStarttls: true,
  useSsl: false,
  shared: false,
  isDefault: true,
});
const newDevice = reactive({
  providerId: '',
  name: '',
  email: '',
  deviceType: 'KINDLE',
  preferredFormat: 'EPUB',
  customSubject: '',
  shared: false,
  isDefault: true,
  autoSendEnabled: false,
  autoSendDelayMinutes: 5,
});

// Hardcover state
const hcSettings = ref<HardcoverSettingsView | null>(null);
const hcTokenInput = ref('');
const hcMatches = ref<HardcoverMatchCandidateView[]>([]);
const hcFetching = ref(false);

// Open RSS & Public Shares
const rssFeeds = ref<RssFeedView[]>([]);
const publicShares = ref<PublicShareView[]>([]);

const koreaderCreds = computed(() => credentials.value.filter((c) => c.protocol === 'KOREADER'));
const opdsAndKomgaCreds = computed(() => credentials.value.filter((c) => c.protocol === 'OPDS' || c.protocol === 'KOMGA'));

function copyText(text: string): void {
  void navigator.clipboard?.writeText(text);
  toast.push(t('common.copied'), 'success');
}

async function loadAll(): Promise<void> {
  const tasks: Promise<unknown>[] = [];
  if (auth.hasPermission('CAN_SYNC_KOBO')) {
    koboLoading.value = true;
    tasks.push(
      apiRequest<KoboSettingsView>('/api/v1/kobo/settings')
        .then((res) => { kobo.value = res; })
        .catch(() => { kobo.value = null; })
        .finally(() => { koboLoading.value = false; }),
    );
  }
  tasks.push(
    apiRequest<ProtocolCredentialView[]>('/api/v1/protocols/credentials')
      .then((res) => { credentials.value = res; })
      .catch(() => { credentials.value = []; }),
  );
  if (auth.hasPermission('CAN_SEND_EMAIL')) {
    tasks.push(
      apiRequest<EmailProviderView[]>('/api/v1/email/providers').then((r) => { providers.value = r; }).catch(() => {}),
      apiRequest<EreaderDeviceView[]>('/api/v1/email/devices').then((r) => { devices.value = r; }).catch(() => {}),
      apiRequest<ScheduledAutoSendView[]>('/api/v1/email/auto-sends').then((r) => { autoSends.value = r; }).catch(() => {}),
    );
  }
  tasks.push(
    apiRequest<HardcoverSettingsView>('/api/v1/hardcover/settings').then((r) => { hcSettings.value = r; }).catch(() => {}),
    apiRequest<HardcoverMatchCandidateView[]>('/api/v1/hardcover/matches?status=PENDING').then((r) => { hcMatches.value = r; }).catch(() => {}),
  );
  if (auth.hasPermission('CAN_CREATE_RSS')) {
    tasks.push(apiRequest<RssFeedView[]>('/api/v1/rss').then((r) => { rssFeeds.value = r; }).catch(() => {}));
  }
  if (auth.hasPermission('CAN_SHARE_PUBLIC')) {
    tasks.push(apiRequest<PublicShareView[]>('/api/v1/shares').then((r) => { publicShares.value = r; }).catch(() => {}));
  }
  await Promise.all(tasks);
}

// Kobo Actions
async function saveKobo(): Promise<void> {
  if (!kobo.value) return;
  try {
    kobo.value = await apiRequest<KoboSettingsView>('/api/v1/kobo/settings', {
      method: 'PUT',
      body: {
        proxyEnabled: kobo.value.proxyEnabled,
        autoSyncAllShelves: kobo.value.autoSyncAllShelves,
        convertToKepub: kobo.value.convertToKepub,
        convertCbxToKepub: kobo.value.convertCbxToKepub,
        cbxJpegQuality: kobo.value.cbxJpegQuality,
        progressMinThreshold: kobo.value.progressMinThreshold,
        progressFinishedThreshold: kobo.value.progressFinishedThreshold,
      },
    });
    toast.push(t('common.saved'), 'success');
  } catch (e) {
    toast.push(e instanceof ApiError ? e.detail : String(e), 'danger');
  }
}

async function rotateKoboToken(): Promise<void> {
  kobo.value = await apiRequest<KoboSettingsView>('/api/v1/kobo/token/rotate', { method: 'POST' });
  toast.push('Token Kobo régénéré', 'success');
}

async function forceKoboFullSync(): Promise<void> {
  kobo.value = await apiRequest<KoboSettingsView>('/api/v1/kobo/force-full-sync', { method: 'POST' });
  toast.push('Resynchronisation complète programmée', 'success');
}

// Protocol Credentials Actions
async function createCredential(protocol: 'OPDS' | 'KOMGA' | 'KOREADER'): Promise<void> {
  if (!newCred.username.trim() || !newCred.password) return;
  try {
    await apiRequest<ProtocolCredentialView>('/api/v1/protocols/credentials', {
      method: 'POST',
      body: {
        protocol,
        username: newCred.username.trim(),
        password: newCred.password,
        opdsSortOrder: newCred.opdsSortOrder,
        opdsMenu: newCred.opdsMenu,
      },
    });
    newCred.username = '';
    newCred.password = '';
    credentials.value = await apiRequest<ProtocolCredentialView[]>('/api/v1/protocols/credentials');
    toast.push(t('common.saved'), 'success');
  } catch (e) {
    toast.push(e instanceof ApiError ? e.detail : String(e), 'danger');
  }
}

async function deleteCredential(id: string): Promise<void> {
  await apiRequest(`/api/v1/protocols/credentials/${id}`, { method: 'DELETE' });
  credentials.value = credentials.value.filter((c) => c.id !== id);
  toast.push(t('common.saved'), 'success');
}

function toggleMenuKey(key: string): void {
  const idx = newCred.opdsMenu.indexOf(key);
  if (idx >= 0) newCred.opdsMenu.splice(idx, 1);
  else newCred.opdsMenu.push(key);
}

// Email Provider & Device Actions
async function createProvider(): Promise<void> {
  try {
    await apiRequest<EmailProviderView>('/api/v1/email/providers', {
      method: 'POST',
      body: { ...newProvider },
    });
    newProvider.name = '';
    newProvider.passwordOrToken = '';
    providers.value = await apiRequest<EmailProviderView[]>('/api/v1/email/providers');
    toast.push(t('common.saved'), 'success');
  } catch (e) {
    toast.push(e instanceof ApiError ? e.detail : String(e), 'danger');
  }
}

async function deleteProvider(id: string): Promise<void> {
  await apiRequest(`/api/v1/email/providers/${id}`, { method: 'DELETE' });
  providers.value = providers.value.filter((p) => p.id !== id);
}

async function createDevice(): Promise<void> {
  try {
    await apiRequest<EreaderDeviceView>('/api/v1/email/devices', {
      method: 'POST',
      body: {
        ...newDevice,
        providerId: newDevice.providerId || null,
        customSubject: newDevice.customSubject || null,
      },
    });
    newDevice.name = '';
    newDevice.email = '';
    devices.value = await apiRequest<EreaderDeviceView[]>('/api/v1/email/devices');
    toast.push(t('common.saved'), 'success');
  } catch (e) {
    toast.push(e instanceof ApiError ? e.detail : String(e), 'danger');
  }
}

async function deleteDevice(id: string): Promise<void> {
  await apiRequest(`/api/v1/email/devices/${id}`, { method: 'DELETE' });
  devices.value = devices.value.filter((d) => d.id !== id);
}

async function cancelAutoSend(id: string): Promise<void> {
  await apiRequest(`/api/v1/email/auto-sends/${id}`, { method: 'DELETE' });
  autoSends.value = await apiRequest<ScheduledAutoSendView[]>('/api/v1/email/auto-sends');
}

// Hardcover Actions
async function saveHardcover(): Promise<void> {
  if (!hcSettings.value) return;
  try {
    hcSettings.value = await apiRequest<HardcoverSettingsView>('/api/v1/hardcover/settings', {
      method: 'PUT',
      body: {
        apiToken: hcTokenInput.value.trim() || undefined,
        syncProgress: hcSettings.value.syncProgress,
        syncAnnotations: hcSettings.value.syncAnnotations,
        autoFetchIds: hcSettings.value.autoFetchIds,
      },
    });
    hcTokenInput.value = '';
    toast.push(t('common.saved'), 'success');
  } catch (e) {
    toast.push(e instanceof ApiError ? e.detail : String(e), 'danger');
  }
}

async function runHardcoverAutoFetch(): Promise<void> {
  hcFetching.value = true;
  try {
    hcMatches.value = await apiRequest<HardcoverMatchCandidateView[]>('/api/v1/hardcover/auto-fetch?limit=10', { method: 'POST' });
    toast.push(`${hcMatches.value.length} correspondance(s) en attente`, 'success');
  } catch (e) {
    toast.push(e instanceof ApiError ? e.detail : String(e), 'danger');
  } finally {
    hcFetching.value = false;
  }
}

async function reviewHardcoverMatch(id: string, approve: boolean): Promise<void> {
  await apiRequest(`/api/v1/hardcover/matches/${id}/${approve ? 'approve' : 'reject'}`, { method: 'POST' });
  hcMatches.value = hcMatches.value.filter((m) => m.id !== id);
  toast.push(approve ? 'ID Hardcover lié' : 'Candidat ignoré', 'success');
}

// RSS & Shares Actions
async function deleteRss(id: string): Promise<void> {
  await apiRequest(`/api/v1/rss/${id}`, { method: 'DELETE' });
  rssFeeds.value = rssFeeds.value.filter((f) => f.id !== id);
  toast.push(t('common.saved'), 'success');
}

async function deleteShare(id: string): Promise<void> {
  await apiRequest(`/api/v1/shares/${id}`, { method: 'DELETE' });
  publicShares.value = publicShares.value.filter((s) => s.id !== id);
  toast.push(t('common.saved'), 'success');
}

onMounted(() => void loadAll());
</script>

<template>
  <div class="space-y-6">
    <div class="flex flex-wrap items-start justify-between gap-4">
      <div>
        <h1 class="text-2xl font-semibold tracking-tight flex items-center gap-2.5">
          <Tablet class="h-6 w-6" :style="{ color: 'var(--yolk-accent-text)' }" />
          {{ t('protocols.title') }}
        </h1>
        <p class="mt-1 text-sm text-[var(--yolk-fg-muted)]">{{ t('protocols.subtitle') }}</p>
      </div>
      <div class="flex flex-wrap items-center gap-2">
        <RouterLink v-if="auth.einkLiteEnabled" to="/account/remote-approve">
          <YButton size="sm" variant="secondary">
            <QrCode class="h-4 w-4" />
            Approuver une liseuse (QR)
          </YButton>
        </RouterLink>
        <a v-if="auth.einkLiteEnabled" href="/lite" target="_blank" rel="noopener">
          <YButton size="sm" variant="secondary">
            <ExternalLink class="h-4 w-4" />
            {{ t('protocols.einkLite') }}
          </YButton>
        </a>
      </div>
    </div>

    <!-- 6-Tab Bar -->
    <div class="flex flex-wrap gap-1.5 border-b border-[var(--yolk-border)] pb-2">
      <button
        v-for="tab in ([
          { id: 'kobo', label: t('protocols.tabKobo') },
          { id: 'koreader', label: t('protocols.tabKoreader') },
          { id: 'opds', label: t('protocols.tabOpdsKomga') },
          { id: 'email', label: t('protocols.tabEmail') },
          { id: 'hardcover', label: t('protocols.tabHardcover') },
          { id: 'sharing', label: t('protocols.tabSharing') },
        ] as const)"
        :key="tab.id"
        type="button"
        class="rounded-lg px-3 py-1.5 text-sm font-medium transition-colors cursor-pointer"
        :style="activeTab === tab.id ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
        :class="activeTab === tab.id ? '' : 'text-[var(--yolk-fg-muted)] hover:bg-[var(--yolk-surface)]'"
        @click="activeTab = tab.id"
      >
        {{ tab.label }}
      </button>
    </div>

    <!-- TAB 1: KOBO SYNC -->
    <section v-if="activeTab === 'kobo'" class="rounded-xl yolk-surface p-6 space-y-5">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div>
          <h2 class="text-base font-semibold">Kobo Sync Server</h2>
          <p class="text-xs text-[var(--yolk-fg-muted)]">
            Copiez la ligne ci-dessous dans <code>.kobo/Kobo/Kobo eReader.conf</code>. Mode 100 % hors-ligne activé par défaut.
          </p>
        </div>
        <YBadge v-if="kobo" :tone="kobo.proxyEnabled ? 'warning' : 'accent'">
          {{ kobo.proxyEnabled ? 'Kobo Store Proxy' : '100 % Hors-Ligne (Offline)' }}
        </YBadge>
      </div>

      <div v-if="koboLoading" class="text-sm text-[var(--yolk-fg-muted)]">{{ t('common.loading') }}</div>
      <div v-else-if="!kobo" class="text-sm text-[var(--yolk-fg-muted)]">
        Permission <code>CAN_SYNC_KOBO</code> requise.
      </div>
      <template v-else>
        <div class="flex flex-wrap items-center gap-2">
          <code class="flex-1 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] px-3 py-2 text-xs font-mono truncate">
            api_endpoint={{ origin }}{{ kobo.apiEndpointPath }}
          </code>
          <YButton size="sm" variant="secondary" @click="copyText(`api_endpoint=${origin}${kobo.apiEndpointPath}`)">
            <Copy class="h-3.5 w-3.5" />
            {{ t('common.copy') }}
          </YButton>
          <YButton size="sm" variant="secondary" @click="rotateKoboToken">
            <RefreshCw class="h-3.5 w-3.5" />
            Régénérer le token
          </YButton>
          <YButton size="sm" variant="secondary" @click="forceKoboFullSync">
            Force Full Sync
          </YButton>
        </div>

        <div class="grid gap-3 sm:grid-cols-2 text-sm">
          <label class="flex items-center gap-2.5 cursor-pointer">
            <input v-model="kobo.proxyEnabled" type="checkbox" class="rounded" />
            <span>Activer Kobo Store Proxy (relayer les achats officiels Kobo)</span>
          </label>
          <label class="flex items-center gap-2.5 cursor-pointer">
            <input v-model="kobo.autoSyncAllShelves" type="checkbox" class="rounded" />
            <span>Synchroniser automatiquement toutes mes étagères</span>
          </label>
          <label class="flex items-center gap-2.5 cursor-pointer">
            <input v-model="kobo.convertToKepub" type="checkbox" class="rounded" />
            <span>Convertir EPUB → KEPUB à la volée (Kepubify + KoboSpanMap)</span>
          </label>
          <label class="flex items-center gap-2.5 cursor-pointer">
            <input v-model="kobo.convertCbxToKepub" type="checkbox" class="rounded" />
            <span>Convertir CBZ/CBR/CB7 → KEPUB Fixed-Layout</span>
          </label>
        </div>

        <div class="grid gap-4 sm:grid-cols-3 text-xs">
          <label class="space-y-1">
            <span class="font-medium">Qualité JPEG CBX ({{ kobo.cbxJpegQuality }}%)</span>
            <input v-model.number="kobo.cbxJpegQuality" type="range" min="40" max="100" class="w-full" />
          </label>
          <label class="space-y-1">
            <span class="font-medium">Seuil "En cours" (%)</span>
            <input v-model.number="kobo.progressMinThreshold" type="number" step="0.5" min="0" max="50" class="yolk-input w-full rounded-lg px-2.5 py-1.5" />
          </label>
          <label class="space-y-1">
            <span class="font-medium">Seuil "Lu" (%)</span>
            <input v-model.number="kobo.progressFinishedThreshold" type="number" step="0.5" min="50" max="100" class="yolk-input w-full rounded-lg px-2.5 py-1.5" />
          </label>
        </div>

        <div class="flex items-center justify-between pt-2 border-t border-[var(--yolk-border)]">
          <span class="text-xs text-[var(--yolk-fg-muted)] tabular-nums">
            {{ kobo.syncedBookCount }} livre(s) synchronisé(s)
            <template v-if="kobo.lastSyncAt"> · Dernière sync : {{ new Date(kobo.lastSyncAt).toLocaleString() }}</template>
          </span>
          <YButton size="sm" @click="saveKobo">{{ t('common.save') }}</YButton>
        </div>
      </template>
    </section>

    <!-- TAB 2: KOREADER SYNC -->
    <section v-if="activeTab === 'koreader'" class="rounded-xl yolk-surface p-6 space-y-5">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div>
          <h2 class="text-base font-semibold">KOReader Sync (Triple Position Bridge)</h2>
          <p class="text-xs text-[var(--yolk-fg-muted)]">
            Serveur compatible plugin officiel Progress Sync (<code>partialMD5</code> avec historique de checksums + XPointer ↔ CFI ↔ KoboSpan).
          </p>
        </div>
        <a href="/kosync" download="kosync.lua">
          <YButton size="sm" variant="secondary">
            <Download class="h-3.5 w-3.5" />
            Télécharger config Lua (/kosync)
          </YButton>
        </a>
      </div>

      <div class="flex items-center gap-2">
        <code class="flex-1 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] px-3 py-2 text-xs font-mono">
          {{ origin }}/api/koreader
        </code>
        <YButton size="sm" variant="secondary" @click="copyText(`${origin}/api/koreader`)">
          <Copy class="h-3.5 w-3.5" />
          {{ t('common.copy') }}
        </YButton>
      </div>

      <form class="grid gap-3 sm:grid-cols-3 items-end" @submit.prevent="createCredential('KOREADER')">
        <label class="space-y-1 text-xs">
          <span class="font-medium">Identifiant KOReader</span>
          <input v-model="newCred.username" required placeholder="mon_koreader" class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm" />
        </label>
        <label class="space-y-1 text-xs">
          <span class="font-medium">Mot de passe (min. 6 car.)</span>
          <input v-model="newCred.password" type="password" required minlength="6" class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm" />
        </label>
        <YButton type="submit" size="sm">
          <Plus class="h-4 w-4" />
          Créer / Mettre à jour
        </YButton>
      </form>

      <ul v-if="koreaderCreds.length" class="divide-y divide-[var(--yolk-border)]">
        <li v-for="c in koreaderCreds" :key="c.id" class="flex items-center justify-between py-2.5 text-sm">
          <div>
            <span class="font-medium font-mono">{{ c.username }}</span>
            <YBadge tone="accent" class="ml-2">KOREADER</YBadge>
          </div>
          <YButton size="sm" variant="ghost" @click="deleteCredential(c.id)">
            <Trash2 class="h-4 w-4" />
          </YButton>
        </li>
      </ul>
    </section>

    <!-- TAB 3: OPDS 1.2 & KOMGA API -->
    <section v-if="activeTab === 'opds'" class="rounded-xl yolk-surface p-6 space-y-5">
      <div>
        <h2 class="text-base font-semibold">OPDS 1.2 (+ OpenSearch) &amp; Komga API</h2>
        <p class="text-xs text-[var(--yolk-fg-muted)]">
          Pour KOReader, Moon+ Reader, PocketBook, Thorium (OPDS) et Mihon, Panels, Paperback, Komelia (Komga API, Clean Mode <code>?clean=true</code>).
        </p>
      </div>

      <div class="grid gap-2 sm:grid-cols-2">
        <div class="flex items-center gap-2">
          <code class="flex-1 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] px-3 py-2 text-xs font-mono truncate">
            {{ origin }}/opds
          </code>
          <YButton size="sm" variant="secondary" @click="copyText(`${origin}/opds`)"><Copy class="h-3.5 w-3.5" /></YButton>
        </div>
        <div class="flex items-center gap-2">
          <code class="flex-1 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] px-3 py-2 text-xs font-mono truncate">
            {{ origin }}/komga/api/v1
          </code>
          <YButton size="sm" variant="secondary" @click="copyText(`${origin}/komga/api/v1`)"><Copy class="h-3.5 w-3.5" /></YButton>
        </div>
      </div>

      <form class="space-y-4 rounded-lg border border-[var(--yolk-border)] p-4" @submit.prevent="createCredential(newCred.protocol)">
        <div class="grid gap-3 sm:grid-cols-4">
          <label class="space-y-1 text-xs">
            <span class="font-medium">Protocole</span>
            <select v-model="newCred.protocol" class="yolk-input w-full rounded-lg px-2.5 py-1.5 text-sm">
              <option value="OPDS">OPDS 1.2</option>
              <option value="KOMGA">Komga API</option>
            </select>
          </label>
          <label class="space-y-1 text-xs">
            <span class="font-medium">Identifiant</span>
            <input v-model="newCred.username" required class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm" />
          </label>
          <label class="space-y-1 text-xs">
            <span class="font-medium">Mot de passe</span>
            <input v-model="newCred.password" type="password" required minlength="6" class="yolk-input w-full rounded-lg px-3 py-1.5 text-sm" />
          </label>
          <label v-if="newCred.protocol === 'OPDS'" class="space-y-1 text-xs">
            <span class="font-medium">Tri OPDS par défaut</span>
            <select v-model="newCred.opdsSortOrder" class="yolk-input w-full rounded-lg px-2.5 py-1.5 text-sm">
              <option v-for="s in OPDS_SORTS" :key="s.value" :value="s.value">{{ s.label }}</option>
            </select>
          </label>
        </div>

        <div v-if="newCred.protocol === 'OPDS'" class="space-y-1.5">
          <div class="text-xs font-medium">Entrées visibles du menu racine OPDS :</div>
          <div class="flex flex-wrap gap-1.5">
            <button
              v-for="k in OPDS_MENU_KEYS"
              :key="k"
              type="button"
              class="rounded-md border px-2 py-0.5 text-xs cursor-pointer"
              :style="newCred.opdsMenu.includes(k) ? { borderColor: 'var(--yolk-accent)', backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : { borderColor: 'var(--yolk-border)' }"
              @click="toggleMenuKey(k)"
            >
              {{ k }}
            </button>
          </div>
        </div>

        <YButton type="submit" size="sm">
          <Plus class="h-4 w-4" />
          Enregistrer l'identifiant {{ newCred.protocol }}
        </YButton>
      </form>

      <ul v-if="opdsAndKomgaCreds.length" class="divide-y divide-[var(--yolk-border)]">
        <li v-for="c in opdsAndKomgaCreds" :key="c.id" class="flex items-center justify-between py-2.5 text-sm">
          <div class="flex items-center gap-2">
            <span class="font-mono font-medium">{{ c.username }}</span>
            <YBadge :tone="c.protocol === 'OPDS' ? 'accent' : 'neutral'">{{ c.protocol }}</YBadge>
            <span v-if="c.protocol === 'OPDS'" class="text-xs text-[var(--yolk-fg-muted)]">Tri : {{ c.opdsSortOrder }}</span>
          </div>
          <YButton size="sm" variant="ghost" @click="deleteCredential(c.id)">
            <Trash2 class="h-4 w-4" />
          </YButton>
        </li>
      </ul>
    </section>

    <!-- TAB 4: SEND-TO-EREADER EMAIL -->
    <section v-if="activeTab === 'email'" class="space-y-5">
      <div class="grid gap-5 lg:grid-cols-2">
        <!-- SMTP / Gmail OAuth2 Providers -->
        <div class="rounded-xl yolk-surface p-5 space-y-4">
          <h2 class="text-base font-semibold flex items-center gap-2">
            <Mail class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
            Serveurs SMTP / Gmail OAuth2
          </h2>
          <form class="grid gap-2.5 sm:grid-cols-2 text-xs" @submit.prevent="createProvider">
            <input v-model="newProvider.name" required placeholder="Nom (ex. Mon SMTP)" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm" />
            <select v-model="newProvider.providerType" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm">
              <option value="SMTP">SMTP Standard</option>
              <option value="GMAIL_OAUTH2">Gmail XOAUTH2</option>
            </select>
            <input v-if="newProvider.providerType === 'SMTP'" v-model="newProvider.host" required placeholder="smtp.example.com" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm" />
            <input v-model.number="newProvider.port" type="number" placeholder="587" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm" />
            <input v-model="newProvider.fromAddress" type="email" required placeholder="from@example.com" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm" />
            <input v-model="newProvider.username" placeholder="Utilisateur SMTP" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm" />
            <input v-model="newProvider.passwordOrToken" type="password" placeholder="Mot de passe / Token OAuth2" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm sm:col-span-2" />
            <label class="flex items-center gap-2 cursor-pointer">
              <input v-model="newProvider.useStarttls" type="checkbox" /> STARTTLS
            </label>
            <label v-if="auth.isAdmin" class="flex items-center gap-2 cursor-pointer">
              <input v-model="newProvider.shared" type="checkbox" /> Partagé à tous
            </label>
            <div class="sm:col-span-2">
              <YButton type="submit" size="sm"><Plus class="h-4 w-4" />Ajouter serveur</YButton>
            </div>
          </form>

          <ul v-if="providers.length" class="divide-y divide-[var(--yolk-border)] text-sm">
            <li v-for="p in providers" :key="p.id" class="flex items-center justify-between py-2">
              <div>
                <div class="font-medium">{{ p.name }} <YBadge tone="neutral">{{ p.providerType }}</YBadge></div>
                <div class="text-xs text-[var(--yolk-fg-muted)]">{{ p.host }}:{{ p.port }} · {{ p.fromAddress }}</div>
              </div>
              <YButton size="sm" variant="ghost" @click="deleteProvider(p.id)"><Trash2 class="h-4 w-4" /></YButton>
            </li>
          </ul>
        </div>

        <!-- E-Reader Devices -->
        <div class="rounded-xl yolk-surface p-5 space-y-4">
          <h2 class="text-base font-semibold">Liseuses enregistrées &amp; Auto-Send différé</h2>
          <form class="grid gap-2.5 sm:grid-cols-2 text-xs" @submit.prevent="createDevice">
            <input v-model="newDevice.name" required placeholder="Mon Kindle Paperwhite" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm" />
            <input v-model="newDevice.email" type="email" required placeholder="lecteur@kindle.com" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm" />
            <select v-model="newDevice.deviceType" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm">
              <option value="KINDLE">Kindle</option>
              <option value="KOBO">Kobo</option>
              <option value="POCKETBOOK">PocketBook</option>
              <option value="TOLINO">Tolino</option>
              <option value="GENERIC">Générique</option>
            </select>
            <select v-model="newDevice.preferredFormat" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm">
              <option value="EPUB">EPUB</option>
              <option value="MOBI">MOBI (auto-convert Calibre)</option>
              <option value="AZW3">AZW3 (auto-convert Calibre)</option>
              <option value="PDF">PDF</option>
            </select>
            <input v-model="newDevice.customSubject" placeholder="Objet custom (ex. convert)" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm" />
            <label class="flex items-center gap-2 cursor-pointer">
              <input v-model="newDevice.autoSendEnabled" type="checkbox" />
              Auto-Send (/ingest) — délai
              <input v-model.number="newDevice.autoSendDelayMinutes" type="number" min="1" max="60" class="yolk-input w-14 rounded px-1.5 py-0.5 text-xs" /> min
            </label>
            <div class="sm:col-span-2">
              <YButton type="submit" size="sm"><Plus class="h-4 w-4" />Ajouter liseuse</YButton>
            </div>
          </form>

          <ul v-if="devices.length" class="divide-y divide-[var(--yolk-border)] text-sm">
            <li v-for="d in devices" :key="d.id" class="flex items-center justify-between py-2">
              <div>
                <div class="font-medium">
                  {{ d.name }}
                  <YBadge tone="accent">{{ d.preferredFormat }}</YBadge>
                  <YBadge v-if="d.autoSendEnabled" tone="warning" class="ml-1">Auto {{ d.autoSendDelayMinutes }}m</YBadge>
                </div>
                <div class="text-xs text-[var(--yolk-fg-muted)]">{{ d.email }}</div>
              </div>
              <YButton size="sm" variant="ghost" @click="deleteDevice(d.id)"><Trash2 class="h-4 w-4" /></YButton>
            </li>
          </ul>
        </div>
      </div>

      <!-- Persistent Delayed Auto-Send Queue -->
      <div v-if="autoSends.length" class="rounded-xl yolk-surface p-5 space-y-3">
        <h3 class="text-sm font-semibold">File d'attente Auto-Send différé</h3>
        <ul class="divide-y divide-[var(--yolk-border)] text-xs">
          <li v-for="j in autoSends" :key="j.id" class="flex items-center justify-between py-2">
            <div>
              <YBadge :tone="j.status === 'SENT' ? 'accent' : j.status === 'FAILED' ? 'danger' : 'neutral'">{{ j.status }}</YBadge>
              <span class="ml-2 font-mono">{{ j.workId }}</span>
              <span class="ml-2 text-[var(--yolk-fg-muted)]">Envoi après : {{ new Date(j.sendAfter).toLocaleString() }}</span>
            </div>
            <YButton v-if="j.status === 'PENDING'" size="sm" variant="ghost" @click="cancelAutoSend(j.id)">Annuler</YButton>
          </li>
        </ul>
      </div>
    </section>

    <!-- TAB 5: HARDCOVER.APP SYNC -->
    <section v-if="activeTab === 'hardcover'" class="space-y-5">
      <div class="rounded-xl yolk-surface p-6 space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h2 class="text-base font-semibold flex items-center gap-2">
              <BookCheck class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
              Hardcover.app Sync (GraphQL)
            </h2>
            <p class="text-xs text-[var(--yolk-fg-muted)]">
              Synchronisez votre progression (en pages exactes), vos statuts et vos annotations vers Hardcover.app. Token chiffré AES-256-GCM.
            </p>
          </div>
          <YBadge v-if="hcSettings" :tone="hcSettings.hasApiToken ? 'accent' : 'neutral'">
            {{ hcSettings.hasApiToken ? 'Token configuré' : 'Non configuré' }}
          </YBadge>
        </div>

        <template v-if="hcSettings">
          <div class="grid gap-3 sm:grid-cols-2">
            <label class="space-y-1 text-xs sm:col-span-2">
              <span class="font-medium">API Token Hardcover.app</span>
              <input v-model="hcTokenInput" type="password" placeholder="Bearer eyJ… (laisser vide pour conserver)" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
            </label>
            <label class="flex items-center gap-2 text-sm cursor-pointer">
              <input v-model="hcSettings.syncProgress" type="checkbox" />
              Synchroniser progression, statut &amp; notes (1–5★)
            </label>
            <label class="flex items-center gap-2 text-sm cursor-pointer">
              <input v-model="hcSettings.syncAnnotations" type="checkbox" />
              Synchroniser mes surlignages &amp; notes (Reading Journal)
            </label>
            <label class="flex items-center gap-2 text-sm cursor-pointer">
              <input v-model="hcSettings.autoFetchIds" type="checkbox" />
              Auto-Fetch des IDs Hardcover pour les œuvres sans identifiant
            </label>
          </div>
          <div class="flex flex-wrap items-center gap-2 pt-2">
            <YButton size="sm" @click="saveHardcover">{{ t('common.save') }}</YButton>
            <YButton size="sm" variant="secondary" :loading="hcFetching" @click="runHardcoverAutoFetch">
              Rechercher les IDs manquants (Auto-Fetch)
            </YButton>
          </div>
        </template>
      </div>

      <!-- Hardcover Match Queue -->
      <div class="rounded-xl yolk-surface p-5 space-y-3">
        <h3 class="text-sm font-semibold">File de revue des correspondances Hardcover ({{ hcMatches.length }})</h3>
        <div v-if="hcMatches.length === 0" class="text-xs text-[var(--yolk-fg-muted)]">
          Aucune correspondance en attente de validation.
        </div>
        <ul v-else class="divide-y divide-[var(--yolk-border)] text-sm">
          <li v-for="m in hcMatches" :key="m.id" class="flex flex-wrap items-center justify-between gap-2 py-2.5">
            <div>
              <div class="font-medium">{{ m.workTitle }} → <span :style="{ color: 'var(--yolk-accent-text)' }">{{ m.candidateTitle }}</span></div>
              <div class="text-xs text-[var(--yolk-fg-muted)]">
                ID Hardcover #{{ m.candidateHardcoverId }} · {{ m.candidateAuthor ?? '—' }} · Confiance {{ Math.round(m.confidence * 100) }}%
              </div>
            </div>
            <div class="flex items-center gap-1.5">
              <YButton size="sm" @click="reviewHardcoverMatch(m.id, true)"><Check class="h-3.5 w-3.5" />Valider</YButton>
              <YButton size="sm" variant="ghost" @click="reviewHardcoverMatch(m.id, false)"><X class="h-3.5 w-3.5" />Ignorer</YButton>
            </div>
          </li>
        </ul>
      </div>
    </section>

    <!-- TAB 6: OPEN RSS FEEDS & PUBLIC SHARES -->
    <section v-if="activeTab === 'sharing'" class="grid gap-5 lg:grid-cols-2">
      <div class="rounded-xl yolk-surface p-5 space-y-3">
        <h2 class="text-base font-semibold flex items-center gap-2">
          <Rss class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
          Flux RSS ouverts (Podcasting 2.0)
        </h2>
        <div v-if="rssFeeds.length === 0" class="text-xs text-[var(--yolk-fg-muted)]">
          Créez un flux RSS depuis une œuvre, une étagère, une série ou un podcast.
        </div>
        <ul v-else class="divide-y divide-[var(--yolk-border)] text-sm">
          <li v-for="f in rssFeeds" :key="f.id" class="flex items-center justify-between gap-2 py-2.5">
            <div class="min-w-0">
              <div class="font-medium truncate">{{ f.title }}</div>
              <div class="text-xs font-mono text-[var(--yolk-fg-muted)] truncate">{{ origin }}{{ f.feedPath }}</div>
            </div>
            <div class="flex items-center gap-1 shrink-0">
              <YButton size="sm" variant="secondary" @click="copyText(`${origin}${f.feedPath}`)"><Copy class="h-3.5 w-3.5" /></YButton>
              <YButton size="sm" variant="ghost" @click="deleteRss(f.id)"><Trash2 class="h-4 w-4" /></YButton>
            </div>
          </li>
        </ul>
      </div>

      <div class="rounded-xl yolk-surface p-5 space-y-3">
        <h2 class="text-base font-semibold flex items-center gap-2">
          <Share2 class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
          Partages publics protégés (/share)
        </h2>
        <div v-if="publicShares.length === 0" class="text-xs text-[var(--yolk-fg-muted)]">
          Créez un lien de partage public (avec mot de passe, expiration &amp; téléchargement optionnel) depuis la fiche d'une œuvre.
        </div>
        <ul v-else class="divide-y divide-[var(--yolk-border)] text-sm">
          <li v-for="s in publicShares" :key="s.id" class="flex items-center justify-between gap-2 py-2.5">
            <div class="min-w-0">
              <div class="flex items-center gap-1.5 font-medium truncate">
                <span>{{ s.itemTitle }}</span>
                <YBadge v-if="s.passwordProtected" tone="warning"><ShieldCheck class="h-3 w-3" />Mot de passe</YBadge>
                <YBadge tone="neutral">{{ s.viewCount }} vues</YBadge>
              </div>
              <div class="text-xs font-mono text-[var(--yolk-fg-muted)] truncate">{{ origin }}{{ s.sharePath }}</div>
            </div>
            <div class="flex items-center gap-1 shrink-0">
              <YButton size="sm" variant="secondary" @click="copyText(`${origin}${s.sharePath}`)"><Copy class="h-3.5 w-3.5" /></YButton>
              <YButton size="sm" variant="ghost" @click="deleteShare(s.id)"><Trash2 class="h-4 w-4" /></YButton>
            </div>
          </li>
        </ul>
      </div>
    </section>
  </div>
</template>
