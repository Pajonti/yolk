<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  Plus,
  RefreshCw,
  Trash2,
  Stethoscope,
  CheckCircle2,
  AlertTriangle,
  XCircle,
  Send,
  RotateCcw,
} from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import YDialog from '@/components/ui/YDialog.vue';
import { apiRequest } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import type {
  DelayProfileView,
  DownloadClientView,
  ImportListView,
  IndexerView,
  MetadataProfileView,
  NotificationChannelView,
  NotificationDeliveryView,
  PathDoctorReport,
  ProwlarrView,
  QualityProfileView,
} from '@/api/types';

const { t } = useI18n();
const toast = useToastStore();

const tab = ref<'indexers' | 'clients' | 'profiles' | 'importLists' | 'notifications'>('indexers');

const indexers = ref<IndexerView[]>([]);
const prowlarrs = ref<ProwlarrView[]>([]);
const clients = ref<DownloadClientView[]>([]);
const qualityProfiles = ref<QualityProfileView[]>([]);
const metadataProfiles = ref<MetadataProfileView[]>([]);
const delayProfiles = ref<DelayProfileView[]>([]);
const importLists = ref<ImportListView[]>([]);
const notifChannels = ref<NotificationChannelView[]>([]);
const notifDeliveries = ref<NotificationDeliveryView[]>([]);

// Path Doctor Modal
const doctorOpen = ref(false);
const doctorLoading = ref(false);
const doctorReport = ref<PathDoctorReport | null>(null);

// Quick Create Forms
const newIndexer = ref({ name: '', protocol: 'TORZNAB', baseUrl: '', apiKey: '', dailyQueryLimit: 0, freeleechOnly: false });
const newProwlarr = ref({ name: 'Prowlarr', baseUrl: 'http://prowlarr:9696', apiKey: '' });
const newClient = ref({
  name: '',
  clientType: 'QBITTORRENT',
  host: 'qbittorrent',
  port: 8080,
  useSsl: false,
  urlBase: '',
  username: '',
  password: '',
  apiKey: '',
  remotePrefix: '',
  localPrefix: '',
});
const newImportList = ref({ name: '', provider: 'CUSTOM_URL', sourceRef: '', mediaMode: 'EBOOK' });
const newChannel = ref({
  name: '',
  channelType: 'WEBHOOK' as 'WEBHOOK' | 'NTFY' | 'APPRISE' | 'SMTP',
  targetUrl: '',
  authSecret: '',
});

async function refreshAll(): Promise<void> {
  try {
    const [idx, prw, cls, qp, mp, dp, ils, nch, ndel] = await Promise.all([
      apiRequest<IndexerView[]>('/api/v1/acquisition/indexers'),
      apiRequest<ProwlarrView[]>('/api/v1/acquisition/prowlarr'),
      apiRequest<DownloadClientView[]>('/api/v1/acquisition/clients'),
      apiRequest<QualityProfileView[]>('/api/v1/acquisition/profiles/quality'),
      apiRequest<MetadataProfileView[]>('/api/v1/acquisition/profiles/metadata'),
      apiRequest<DelayProfileView[]>('/api/v1/acquisition/profiles/delay'),
      apiRequest<ImportListView[]>('/api/v1/acquisition/import-lists'),
      apiRequest<NotificationChannelView[]>('/api/v1/notifications/channels'),
      apiRequest<NotificationDeliveryView[]>('/api/v1/notifications/deliveries?limit=60'),
    ]);
    indexers.value = idx;
    prowlarrs.value = prw;
    clients.value = cls;
    qualityProfiles.value = qp;
    metadataProfiles.value = mp;
    delayProfiles.value = dp;
    importLists.value = ils;
    notifChannels.value = nch;
    notifDeliveries.value = ndel;
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur chargement configuration acquisition', 'danger');
  }
}

async function createIndexer(): Promise<void> {
  await apiRequest('/api/v1/acquisition/indexers', { method: 'POST', body: newIndexer.value });
  newIndexer.value = { name: '', protocol: 'TORZNAB', baseUrl: '', apiKey: '', dailyQueryLimit: 0, freeleechOnly: false };
  toast.push('Indexeur ajouté', 'success');
  await refreshAll();
}

async function testIndexer(id: string): Promise<void> {
  const res = await apiRequest<{ ok: boolean; serverTitle: string | null; error: string | null }>(
    `/api/v1/acquisition/indexers/${id}/test`,
    { method: 'POST' },
  );
  toast.push(res.ok ? `Caps OK (${res.serverTitle || 'Serveur actif'})` : `Échec : ${res.error}`, res.ok ? 'success' : 'danger');
  await refreshAll();
}

async function deleteIndexer(id: string): Promise<void> {
  await apiRequest(`/api/v1/acquisition/indexers/${id}`, { method: 'DELETE' });
  await refreshAll();
}

async function createProwlarr(): Promise<void> {
  await apiRequest('/api/v1/acquisition/prowlarr', { method: 'POST', body: newProwlarr.value });
  newProwlarr.value = { name: 'Prowlarr', baseUrl: 'http://prowlarr:9696', apiKey: '' };
  toast.push('Instance Prowlarr ajoutée', 'success');
  await refreshAll();
}

async function syncProwlarr(id: string): Promise<void> {
  const res = await apiRequest<{ ok: boolean; message: string; antiWipeTriggered: boolean }>(
    `/api/v1/acquisition/prowlarr/${id}/sync`,
    { method: 'POST' },
  );
  toast.push(res.message, res.ok ? 'success' : res.antiWipeTriggered ? 'warning' : 'danger');
  await refreshAll();
}

async function createClient(): Promise<void> {
  const remaps =
    newClient.value.remotePrefix.trim() && newClient.value.localPrefix.trim()
      ? [{ remotePrefix: newClient.value.remotePrefix.trim(), localPrefix: newClient.value.localPrefix.trim() }]
      : [];
  await apiRequest('/api/v1/acquisition/clients', {
    method: 'POST',
    body: {
      name: newClient.value.name,
      clientType: newClient.value.clientType,
      host: newClient.value.host,
      port: Number(newClient.value.port),
      useSsl: newClient.value.useSsl,
      urlBase: newClient.value.urlBase,
      username: newClient.value.username || null,
      password: newClient.value.password || null,
      apiKey: newClient.value.apiKey || null,
      pathRemaps: remaps,
    },
  });
  newClient.value = {
    name: '',
    clientType: 'QBITTORRENT',
    host: 'qbittorrent',
    port: 8080,
    useSsl: false,
    urlBase: '',
    username: '',
    password: '',
    apiKey: '',
    remotePrefix: '',
    localPrefix: '',
  };
  toast.push('Client de téléchargement ajouté', 'success');
  await refreshAll();
}

async function runPathDoctor(clientId: string): Promise<void> {
  doctorOpen.value = true;
  doctorLoading.value = true;
  doctorReport.value = null;
  try {
    doctorReport.value = await apiRequest<PathDoctorReport>(`/api/v1/acquisition/clients/${clientId}/path-doctor`, {
      method: 'POST',
    });
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur Path Doctor', 'danger');
  } finally {
    doctorLoading.value = false;
  }
}

async function deleteClient(id: string): Promise<void> {
  await apiRequest(`/api/v1/acquisition/clients/${id}`, { method: 'DELETE' });
  await refreshAll();
}

async function createImportList(): Promise<void> {
  await apiRequest('/api/v1/acquisition/import-lists', { method: 'POST', body: newImportList.value });
  newImportList.value = { name: '', provider: 'CUSTOM_URL', sourceRef: '', mediaMode: 'EBOOK' };
  toast.push('Import List créée', 'success');
  await refreshAll();
}

async function syncImportList(id: string): Promise<void> {
  const res = await apiRequest<{ ok: boolean; added?: number; error?: string }>(`/api/v1/acquisition/import-lists/${id}/sync`, {
    method: 'POST',
  });
  toast.push(res.ok ? `Sync OK (${res.added ?? 0} ajouté(s))` : `Erreur : ${res.error}`, res.ok ? 'success' : 'danger');
  await refreshAll();
}

async function createChannel(): Promise<void> {
  await apiRequest('/api/v1/notifications/channels', {
    method: 'POST',
    body: {
      name: newChannel.value.name,
      channelType: newChannel.value.channelType,
      targetUrl: newChannel.value.targetUrl,
      authSecret: newChannel.value.authSecret || null,
      enabled: true,
    },
  });
  newChannel.value = { name: '', channelType: 'WEBHOOK', targetUrl: '', authSecret: '' };
  toast.push('Canal de notification créé', 'success');
  await refreshAll();
}

async function testChannel(id: string): Promise<void> {
  const res = await apiRequest<NotificationDeliveryView>(`/api/v1/notifications/channels/${id}/test`, { method: 'POST' });
  toast.push(
    res.status === 'SENT' ? `Test envoyé (HTTP ${res.httpStatus ?? 200})` : `Échec (${res.lastError ?? res.status})`,
    res.status === 'SENT' ? 'success' : 'danger',
  );
  await refreshAll();
}

async function retryDelivery(id: string): Promise<void> {
  await apiRequest(`/api/v1/notifications/deliveries/${id}/retry`, { method: 'POST' });
  toast.push('Nouvelle tentative planifiée', 'success');
  await refreshAll();
}

async function deleteChannel(id: string): Promise<void> {
  await apiRequest(`/api/v1/notifications/channels/${id}`, { method: 'DELETE' });
  await refreshAll();
}

onMounted(() => void refreshAll());
</script>

<template>
  <div class="space-y-6">
    <div>
      <h1 class="text-2xl font-semibold tracking-tight">{{ t('acquisition.adminTitle') }}</h1>
      <p class="text-sm text-[var(--yolk-fg-muted)]">
        Configurez vos indexeurs, Prowlarr, 7 clients de téléchargement (+ Path Doctor), profils, import lists et notifications Outbox.
      </p>
    </div>

    <!-- Tabs -->
    <div class="flex flex-wrap gap-1 border-b border-[var(--yolk-border)]">
      <button
        v-for="item in ([
          ['indexers', t('acquisition.tabs.indexers')],
          ['clients', t('acquisition.tabs.clients')],
          ['profiles', t('acquisition.tabs.profiles')],
          ['importLists', t('acquisition.tabs.importLists')],
          ['notifications', t('acquisition.tabs.notifications')],
        ] as const)"
        :key="item[0]"
        type="button"
        class="px-4 py-2 text-sm font-medium border-b-2 cursor-pointer"
        :class="tab === item[0] ? 'border-[var(--yolk-accent)] text-[var(--yolk-fg)]' : 'border-transparent text-[var(--yolk-fg-muted)]'"
        @click="tab = item[0]"
      >
        {{ item[1] }}
      </button>
    </div>

    <!-- Tab 1: Indexers & Prowlarr -->
    <div v-if="tab === 'indexers'" class="space-y-6">
      <section class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 space-y-3">
        <h2 class="text-sm font-semibold">Synchronisation Prowlarr (catégories 100xxx & garde anti-wipe)</h2>
        <div class="grid grid-cols-1 sm:grid-cols-4 gap-2">
          <input v-model="newProwlarr.name" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="Nom" />
          <input v-model="newProwlarr.baseUrl" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="http://prowlarr:9696" />
          <input v-model="newProwlarr.apiKey" type="password" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="Clé API Prowlarr" />
          <YButton size="sm" @click="createProwlarr"><Plus class="h-4 w-4" />Ajouter Prowlarr</YButton>
        </div>
        <div v-for="p in prowlarrs" :key="p.id" class="flex items-center justify-between rounded-xl border border-[var(--yolk-border)] bg-[var(--yolk-bg)] p-3 text-sm">
          <div>
            <span class="font-medium">{{ p.name }}</span>
            <span class="ml-2 text-xs font-mono text-[var(--yolk-fg-muted)]">{{ p.baseUrl }}</span>
          </div>
          <YButton size="sm" variant="secondary" @click="syncProwlarr(p.id)">
            <RefreshCw class="h-3.5 w-3.5" /> Synchroniser
          </YButton>
        </div>
      </section>

      <section class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 space-y-3">
        <h2 class="text-sm font-semibold">Indexeurs Newznab / Torznab ({{ indexers.length }})</h2>
        <div class="grid grid-cols-1 sm:grid-cols-5 gap-2">
          <input v-model="newIndexer.name" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="Nom indexeur" />
          <select v-model="newIndexer.protocol" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm">
            <option value="TORZNAB">Torznab</option>
            <option value="NEWZNAB">Newznab</option>
          </select>
          <input v-model="newIndexer.baseUrl" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="https://indexer/api" />
          <input v-model="newIndexer.apiKey" type="password" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="API Key" />
          <YButton size="sm" @click="createIndexer"><Plus class="h-4 w-4" />Ajouter</YButton>
        </div>
        <div class="space-y-2">
          <div v-for="idx in indexers" :key="idx.id" class="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--yolk-border)] bg-[var(--yolk-bg)] p-3 text-sm">
            <div class="space-y-0.5">
              <div class="flex items-center gap-2">
                <span class="font-medium">{{ idx.name }}</span>
                <YBadge>{{ idx.protocol }}</YBadge>
                <YBadge v-if="idx.cooldownUntil" tone="danger">COOLDOWN</YBadge>
                <span class="text-xs font-mono text-[var(--yolk-fg-muted)]">
                  24h: {{ idx.queriesUsed24h }}{{ idx.dailyQueryLimit > 0 ? `/${idx.dailyQueryLimit}` : '' }}
                </span>
              </div>
              <div class="text-xs font-mono text-[var(--yolk-fg-muted)]">{{ idx.baseUrl }}</div>
            </div>
            <div class="flex items-center gap-2">
              <YButton size="sm" variant="secondary" @click="testIndexer(idx.id)">Test Caps</YButton>
              <YButton size="sm" variant="danger" @click="deleteIndexer(idx.id)"><Trash2 class="h-3.5 w-3.5" /></YButton>
            </div>
          </div>
        </div>
      </section>
    </div>

    <!-- Tab 2: Download Clients & 8-Step Path Doctor -->
    <div v-else-if="tab === 'clients'" class="space-y-4">
      <section class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 space-y-3">
        <h2 class="text-sm font-semibold">Nouveau client (SABnzbd, NZBGet, qBittorrent, Transmission, Deluge, rTorrent HTTP/SCGI, slskd)</h2>
        <div class="grid grid-cols-1 sm:grid-cols-4 gap-2">
          <input v-model="newClient.name" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="Nom" />
          <select v-model="newClient.clientType" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm">
            <option value="QBITTORRENT">qBittorrent</option>
            <option value="TRANSMISSION">Transmission</option>
            <option value="DELUGE">Deluge</option>
            <option value="RTORRENT">rTorrent (HTTP / SCGI)</option>
            <option value="SABNZBD">SABnzbd</option>
            <option value="NZBGET">NZBGet</option>
            <option value="SLSKD">slskd (Soulseek >= 0.26)</option>
          </select>
          <input v-model="newClient.host" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="Hôte" />
          <input v-model.number="newClient.port" type="number" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="Port" />
          <input v-model="newClient.urlBase" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="urlBase (ou scgi://)" />
          <input v-model="newClient.username" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="Utilisateur" />
          <input v-model="newClient.password" type="password" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="Mot de passe" />
          <input v-model="newClient.apiKey" type="password" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="API Key (SAB/slskd)" />
          <input v-model="newClient.remotePrefix" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="Remap distant (ex. /data/dl)" />
          <input v-model="newClient.localPrefix" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="Remap local (ex. /downloads)" />
          <div class="sm:col-span-2 flex justify-end">
            <YButton size="sm" @click="createClient"><Plus class="h-4 w-4" />Ajouter le client</YButton>
          </div>
        </div>
      </section>

      <div class="space-y-2.5">
        <div
          v-for="c in clients"
          :key="c.id"
          class="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4"
        >
          <div class="space-y-1">
            <div class="flex items-center gap-2">
              <span class="font-semibold">{{ c.name }}</span>
              <YBadge tone="accent">{{ c.clientType }}</YBadge>
              <YBadge>{{ c.protocol }}</YBadge>
              <YBadge :tone="c.lastHealthStatus === 'HEALTHY' ? 'success' : c.lastHealthStatus === 'ERROR' ? 'danger' : 'neutral'">
                {{ c.lastHealthStatus }}
              </YBadge>
            </div>
            <div class="text-xs font-mono text-[var(--yolk-fg-muted)]">
              {{ c.useSsl ? 'https' : 'http' }}://{{ c.host }}:{{ c.port }}{{ c.urlBase }}
            </div>
          </div>
          <div class="flex items-center gap-2">
            <YButton size="sm" @click="runPathDoctor(c.id)">
              <Stethoscope class="h-4 w-4" />
              {{ t('acquisition.pathDoctor') }}
            </YButton>
            <YButton size="sm" variant="danger" @click="deleteClient(c.id)">
              <Trash2 class="h-3.5 w-3.5" />
            </YButton>
          </div>
        </div>
      </div>
    </div>

    <!-- Tab 3: Quality, Metadata & Delay Profiles -->
    <div v-else-if="tab === 'profiles'" class="grid grid-cols-1 lg:grid-cols-3 gap-4">
      <div class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 space-y-2.5">
        <h2 class="text-sm font-semibold">Profils Qualité ({{ qualityProfiles.length }})</h2>
        <div v-for="qp in qualityProfiles" :key="qp.id" class="rounded-xl border border-[var(--yolk-border)] bg-[var(--yolk-bg)] p-3 text-xs space-y-1">
          <div class="flex items-center justify-between font-semibold">
            <span>{{ qp.name }}</span>
            <YBadge>{{ qp.mediaType }}</YBadge>
          </div>
          <div class="font-mono text-[var(--yolk-fg-muted)]">{{ qp.formats.join(' → ') }}</div>
          <div>Cutoff: <strong>{{ qp.cutoffFormat || '—' }}</strong> • Upgrades: {{ qp.upgradeAllowed ? 'Oui' : 'Non' }}</div>
        </div>
      </div>

      <div class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 space-y-2.5">
        <h2 class="text-sm font-semibold">Profils Métadonnées ({{ metadataProfiles.length }})</h2>
        <div v-for="mp in metadataProfiles" :key="mp.id" class="rounded-xl border border-[var(--yolk-border)] bg-[var(--yolk-bg)] p-3 text-xs space-y-1">
          <div class="font-semibold">{{ mp.name }}</div>
          <div>Langues : <span class="font-mono">{{ mp.allowedLanguages.join(', ') }}</span></div>
          <div>Ignorer packs/coffrets : {{ mp.skipPartsAndSets ? 'Oui' : 'Non' }}</div>
        </div>
      </div>

      <div class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 space-y-2.5">
        <h2 class="text-sm font-semibold">Profils de Délai ({{ delayProfiles.length }})</h2>
        <div v-for="dp in delayProfiles" :key="dp.id" class="rounded-xl border border-[var(--yolk-border)] bg-[var(--yolk-bg)] p-3 text-xs space-y-1">
          <div class="font-semibold">{{ dp.name }}</div>
          <div>Préféré : {{ dp.preferredProtocol }}</div>
          <div>Usenet: {{ dp.usenetDelayMinutes }}m • Torrent: {{ dp.torrentDelayMinutes }}m</div>
        </div>
      </div>
    </div>

    <!-- Tab 4: Import Lists -->
    <div v-else-if="tab === 'importLists'" class="space-y-4">
      <div class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 grid grid-cols-1 sm:grid-cols-4 gap-2">
        <input v-model="newImportList.name" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="Nom de la liste" />
        <select v-model="newImportList.provider" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm">
          <option value="CUSTOM_URL">Custom JSON URL</option>
          <option value="HARDCOVER_LIST">Hardcover List</option>
        </select>
        <input v-model="newImportList.sourceRef" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="URL ou slug de liste" />
        <YButton size="sm" @click="createImportList"><Plus class="h-4 w-4" />Ajouter Liste</YButton>
      </div>
      <div v-for="il in importLists" :key="il.id" class="flex items-center justify-between rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 text-sm">
        <div>
          <div class="font-semibold">{{ il.name }} <YBadge class="ml-1">{{ il.provider }}</YBadge></div>
          <div class="text-xs font-mono text-[var(--yolk-fg-muted)]">{{ il.sourceRef }}</div>
        </div>
        <YButton size="sm" variant="secondary" @click="syncImportList(il.id)"><RefreshCw class="h-3.5 w-3.5" />Sync</YButton>
      </div>
    </div>

    <!-- Tab 5: Notifications Outbox -->
    <div v-else class="space-y-5">
      <section class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 space-y-3">
        <h2 class="text-sm font-semibold">Canaux de notification (Webhook HMAC, ntfy, Apprise, SMTP)</h2>
        <div class="grid grid-cols-1 sm:grid-cols-5 gap-2">
          <input v-model="newChannel.name" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="Nom du canal" />
          <select v-model="newChannel.channelType" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm">
            <option value="WEBHOOK">Webhook JSON + HMAC</option>
            <option value="NTFY">ntfy</option>
            <option value="APPRISE">Apprise API</option>
            <option value="SMTP">SMTP (E-mail)</option>
          </select>
          <input v-model="newChannel.targetUrl" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="URL cible (ou e-mails SMTP)" />
          <input v-model="newChannel.authSecret" type="password" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm" placeholder="Secret / Token / Apprise URLs" />
          <YButton size="sm" @click="createChannel"><Plus class="h-4 w-4" />Ajouter</YButton>
        </div>

        <div class="space-y-2">
          <div v-for="ch in notifChannels" :key="ch.id" class="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[var(--yolk-border)] bg-[var(--yolk-bg)] p-3 text-sm">
            <div>
              <div class="flex items-center gap-2">
                <span class="font-medium">{{ ch.name }}</span>
                <YBadge tone="accent">{{ ch.channelType }}</YBadge>
                <YBadge :tone="ch.enabled ? 'success' : 'danger'">{{ ch.enabled ? 'ACTIF' : 'DÉSACTIVÉ' }}</YBadge>
              </div>
              <div class="text-xs font-mono text-[var(--yolk-fg-muted)]">{{ ch.targetPreview }}</div>
            </div>
            <div class="flex items-center gap-2">
              <YButton size="sm" variant="secondary" @click="testChannel(ch.id)"><Send class="h-3.5 w-3.5" />Tester</YButton>
              <YButton size="sm" variant="danger" @click="deleteChannel(ch.id)"><Trash2 class="h-3.5 w-3.5" /></YButton>
            </div>
          </div>
        </div>
      </section>

      <section class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 space-y-2">
        <h2 class="text-sm font-semibold">Journal Outbox SQLite ({{ notifDeliveries.length }})</h2>
        <div class="space-y-1.5">
          <div
            v-for="d in notifDeliveries"
            :key="d.id"
            class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-2 text-xs"
          >
            <div class="flex items-center gap-2">
              <YBadge :tone="d.status === 'SENT' ? 'success' : d.status === 'DEAD' ? 'danger' : 'warning'">{{ d.status }}</YBadge>
              <span class="font-medium">{{ d.channelName }}</span>
              <span class="font-mono">{{ d.eventType }}</span>
              <span class="text-[var(--yolk-fg-muted)]">({{ d.attemptCount }}/{{ d.maxAttempts }})</span>
              <span v-if="d.lastError" class="text-[var(--yolk-danger-text)]">{{ d.lastError }}</span>
            </div>
            <YButton v-if="d.status !== 'SENT'" size="sm" variant="secondary" @click="retryDelivery(d.id)">
              <RotateCcw class="h-3 w-3" /> Réessayer
            </YButton>
          </div>
        </div>
      </section>
    </div>

    <!-- 8-Step Path Doctor Modal -->
    <YDialog :open="doctorOpen" title="Path Doctor — Diagnostic 8 étapes & Sonde Hardlink" max-width-class="max-w-2xl" @update:open="(v) => (doctorOpen = v)">
      <div v-if="doctorLoading" class="py-8 text-center text-sm text-[var(--yolk-fg-muted)]">
        Exécution de la sonde Path Doctor et test hardlink inode…
      </div>
      <div v-else-if="doctorReport" class="space-y-4">
        <div class="flex flex-wrap items-center gap-2">
          <YBadge :tone="doctorReport.overallHealthy ? 'success' : 'danger'">
            {{ doctorReport.overallHealthy ? 'SAIN' : 'ANOMALIE DÉTECTÉE' }}
          </YBadge>
          <YBadge :tone="doctorReport.hardlinkSupported ? 'success' : 'warning'">
            {{ doctorReport.hardlinkSupported ? 'HARDLINK ZERO-COPY OK' : 'FALLBACK COPIE' }}
          </YBadge>
          <span class="text-xs font-mono text-[var(--yolk-fg-muted)]">{{ doctorReport.resolvedLocalDownloadDir }} → {{ doctorReport.checkedLibraryRoot }}</span>
        </div>

        <div class="space-y-2">
          <div
            v-for="s in doctorReport.steps"
            :key="s.step"
            class="flex items-start gap-2.5 rounded-xl border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] p-2.5 text-xs"
          >
            <CheckCircle2 v-if="s.status === 'PASS'" class="h-4 w-4 shrink-0 text-[var(--yolk-success-text)] mt-0.5" />
            <AlertTriangle v-else-if="s.status === 'WARN'" class="h-4 w-4 shrink-0 text-[var(--yolk-warning-text)] mt-0.5" />
            <XCircle v-else class="h-4 w-4 shrink-0 text-[var(--yolk-danger-text)] mt-0.5" />
            <div class="min-w-0">
              <div class="font-semibold">{{ s.step }}. {{ s.title }}</div>
              <div class="text-[var(--yolk-fg-muted)] break-words">{{ s.detail }}</div>
            </div>
          </div>
        </div>

        <div
          v-if="doctorReport.suggestedRemap"
          class="rounded-xl border border-[var(--yolk-border)] p-3 text-xs space-y-1"
          style="background-color: var(--yolk-accent-tint)"
        >
          <div class="font-semibold">Suggestion Path Remap :</div>
          <div class="font-mono">{{ doctorReport.suggestedRemap.remotePrefix }} → {{ doctorReport.suggestedRemap.localPrefix }}</div>
          <div>{{ doctorReport.suggestedRemap.reason }}</div>
        </div>
      </div>
    </YDialog>
  </div>
</template>
