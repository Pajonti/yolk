<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { Search, Plus, Check, X, Trash2, BookOpen, Headphones, Layers } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest } from '@/api/client';
import { useAuthStore } from '@/stores/auth';
import { useRealtimeStore } from '@/stores/realtime';
import { useToastStore } from '@/stores/toast';
import type { RequestSearchItem, RequestView } from '@/api/types';

const { t } = useI18n();
const auth = useAuthStore();
const realtime = useRealtimeStore();
const toast = useToastStore();

const canModerate = computed(() => auth.isAdmin || auth.hasPermission('CAN_MANAGE_REQUESTS'));
const activeTab = ref<'search' | 'mine' | 'moderation'>('search');

const query = ref('');
const searching = ref(false);
const searchResults = ref<RequestSearchItem[]>([]);
const selectedMediaMode = ref<'EBOOK' | 'AUDIOBOOK' | 'BOTH'>('EBOOK');
const selectedLanguage = ref('fr');
const manualTitle = ref('');
const manualAuthor = ref('');
const manualKind = ref<'BOOK' | 'AUTHOR'>('BOOK');

const requests = ref<RequestView[]>([]);
let unsub: (() => void) | null = null;

async function runSearch(): Promise<void> {
  if (!query.value.trim()) return;
  searching.value = true;
  try {
    searchResults.value = await apiRequest<RequestSearchItem[]>(
      `/api/v1/requests/search?q=${encodeURIComponent(query.value.trim())}`,
    );
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur recherche', 'danger');
  } finally {
    searching.value = false;
  }
}

async function loadRequests(): Promise<void> {
  try {
    requests.value = await apiRequest<RequestView[]>('/api/v1/requests');
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur chargement requêtes', 'danger');
  }
}

async function requestFromSearch(item: RequestSearchItem): Promise<void> {
  try {
    const created = await apiRequest<RequestView>('/api/v1/requests', {
      method: 'POST',
      body: {
        kind: 'BOOK',
        foreignId: item.foreignId,
        provider: item.provider,
        title: item.title,
        authorName: item.authorName,
        coverUrl: item.coverUrl,
        mediaMode: selectedMediaMode.value,
        language: selectedLanguage.value,
        existingWorkId: item.existingWorkId,
      },
    });
    toast.push(
      created.autoApproved ? `Requête auto-approuvée : ${created.title}` : `Requête envoyée : ${created.title}`,
      'success',
    );
    await loadRequests();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Échec création requête', 'danger');
  }
}

async function submitManualRequest(): Promise<void> {
  if (!manualTitle.value.trim()) return;
  try {
    const created = await apiRequest<RequestView>('/api/v1/requests', {
      method: 'POST',
      body: {
        kind: manualKind.value,
        title: manualTitle.value.trim(),
        authorName: manualAuthor.value.trim() || null,
        mediaMode: selectedMediaMode.value,
        language: selectedLanguage.value,
      },
    });
    manualTitle.value = '';
    manualAuthor.value = '';
    toast.push(created.autoApproved ? 'Requête auto-approuvée' : 'Requête créée', 'success');
    activeTab.value = 'mine';
    await loadRequests();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Échec création requête', 'danger');
  }
}

async function approve(id: string): Promise<void> {
  await apiRequest(`/api/v1/requests/${id}/approve`, { method: 'POST', body: { note: '' } });
  toast.push('Requête approuvée', 'success');
  await loadRequests();
}

async function decline(id: string): Promise<void> {
  const note = window.prompt('Motif du refus (optionnel) :') ?? '';
  await apiRequest(`/api/v1/requests/${id}/decline`, { method: 'POST', body: { note } });
  toast.push('Requête refusée', 'warning');
  await loadRequests();
}

async function removeReq(id: string): Promise<void> {
  await apiRequest(`/api/v1/requests/${id}`, { method: 'DELETE' });
  await loadRequests();
}

function statusTone(status: string): 'neutral' | 'success' | 'warning' | 'danger' {
  if (status === 'APPROVED' || status === 'FULFILLED') return 'success';
  if (status === 'DECLINED' || status === 'FAILED') return 'danger';
  return 'warning';
}

const pendingModeration = computed(() => requests.value.filter((r) => r.status === 'PENDING'));

onMounted(() => {
  void loadRequests();
  unsub = realtime.subscribe((msg) => {
    if (msg.type === 'REQUEST_UPDATED') {
      void loadRequests();
    }
  });
});

onUnmounted(() => {
  unsub?.();
});
</script>

<template>
  <div class="space-y-6">
    <div>
      <h1 class="text-2xl font-semibold tracking-tight">{{ t('acquisition.requestsTitle') }}</h1>
      <p class="text-sm text-[var(--yolk-fg-muted)]">
        Recherchez un livre ou un auteur, choisissez le format souhaité (Ebook, Audiobook ou les deux) et suivez vos demandes.
      </p>
    </div>

    <!-- Tabs -->
    <div class="flex flex-wrap gap-1 border-b border-[var(--yolk-border)]">
      <button
        type="button"
        class="px-4 py-2 text-sm font-medium border-b-2 cursor-pointer"
        :class="activeTab === 'search' ? 'border-[var(--yolk-accent)] text-[var(--yolk-fg)]' : 'border-transparent text-[var(--yolk-fg-muted)]'"
        @click="activeTab = 'search'"
      >
        Nouvelle requête
      </button>
      <button
        type="button"
        class="px-4 py-2 text-sm font-medium border-b-2 cursor-pointer"
        :class="activeTab === 'mine' ? 'border-[var(--yolk-accent)] text-[var(--yolk-fg)]' : 'border-transparent text-[var(--yolk-fg-muted)]'"
        @click="activeTab = 'mine'"
      >
        Mes requêtes ({{ requests.length }})
      </button>
      <button
        v-if="canModerate"
        type="button"
        class="px-4 py-2 text-sm font-medium border-b-2 cursor-pointer"
        :class="activeTab === 'moderation' ? 'border-[var(--yolk-accent)] text-[var(--yolk-fg)]' : 'border-transparent text-[var(--yolk-fg-muted)]'"
        @click="activeTab = 'moderation'"
      >
        Modération ({{ pendingModeration.length }} en attente)
      </button>
    </div>

    <!-- Tab 1: Search & Create Request -->
    <div v-if="activeTab === 'search'" class="space-y-5">
      <div class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 space-y-3">
        <div class="flex flex-wrap gap-2">
          <input
            v-model="query"
            type="text"
            class="flex-1 min-w-[220px] rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-2 text-sm"
            placeholder="Rechercher un titre, un auteur ou un ISBN…"
            @keyup.enter="runSearch"
          />
          <select
            v-model="selectedMediaMode"
            class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-2 text-sm"
          >
            <option value="EBOOK">Ebook</option>
            <option value="AUDIOBOOK">Audiobook</option>
            <option value="BOTH">Ebook + Audiobook</option>
          </select>
          <select
            v-model="selectedLanguage"
            class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-2 text-sm"
          >
            <option value="fr">FR</option>
            <option value="en">EN</option>
            <option value="de">DE</option>
            <option value="es">ES</option>
          </select>
          <YButton :disabled="searching" @click="runSearch">
            <Search class="h-4 w-4" />
            Rechercher
          </YButton>
        </div>

        <div v-if="searchResults.length > 0" class="grid grid-cols-1 md:grid-cols-2 gap-3 pt-2">
          <div
            v-for="item in searchResults"
            :key="`${item.provider}-${item.foreignId}`"
            class="flex items-center justify-between gap-3 rounded-xl border border-[var(--yolk-border)] bg-[var(--yolk-bg)] p-3"
          >
            <div class="min-w-0 space-y-0.5">
              <div class="font-medium text-sm truncate">{{ item.title }}</div>
              <div class="text-xs text-[var(--yolk-fg-muted)] truncate">
                {{ item.authorName || 'Auteur inconnu' }}
                <span v-if="item.publishedYear">• {{ item.publishedYear }}</span>
              </div>
              <div class="flex gap-1 pt-0.5">
                <YBadge v-if="item.alreadyInCatalog" tone="success">
                  Déjà en catalogue ({{ item.existingMediaMode }})
                </YBadge>
                <YBadge v-else>{{ item.provider }}</YBadge>
              </div>
            </div>
            <YButton size="sm" @click="requestFromSearch(item)">
              <Plus class="h-3.5 w-3.5" />
              {{ item.alreadyInCatalog ? 'Demander format' : 'Demander' }}
            </YButton>
          </div>
        </div>
      </div>

      <!-- Manual Request Form (Book or Full Author) -->
      <div class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 space-y-3">
        <h2 class="text-sm font-semibold">Requête manuelle (Livre ou Auteur complet)</h2>
        <div class="grid grid-cols-1 sm:grid-cols-4 gap-2">
          <select v-model="manualKind" class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-2 text-sm">
            <option value="BOOK">Livre</option>
            <option value="AUTHOR">Auteur complet</option>
          </select>
          <input
            v-model="manualTitle"
            type="text"
            class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-2 text-sm"
            :placeholder="manualKind === 'AUTHOR' ? 'Nom de l’auteur' : 'Titre du livre'"
          />
          <input
            v-if="manualKind === 'BOOK'"
            v-model="manualAuthor"
            type="text"
            class="rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-2 text-sm"
            placeholder="Auteur (optionnel)"
          />
          <YButton @click="submitManualRequest">
            <Plus class="h-4 w-4" />
            Soumettre
          </YButton>
        </div>
      </div>
    </div>

    <!-- Tab 2: My Requests -->
    <div v-else-if="activeTab === 'mine'" class="space-y-2.5">
      <div
        v-for="r in requests"
        :key="r.id"
        class="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4"
      >
        <div class="space-y-1">
          <div class="flex flex-wrap items-center gap-2">
            <YBadge :tone="statusTone(r.status)">{{ r.status }}</YBadge>
            <YBadge>{{ r.kind }}</YBadge>
            <span class="inline-flex items-center gap-1 text-xs text-[var(--yolk-fg-muted)]">
              <BookOpen v-if="r.mediaMode === 'EBOOK'" class="h-3.5 w-3.5" />
              <Headphones v-else-if="r.mediaMode === 'AUDIOBOOK'" class="h-3.5 w-3.5" />
              <Layers v-else class="h-3.5 w-3.5" />
              {{ r.mediaMode }} ({{ r.language.toUpperCase() }})
            </span>
            <span class="font-semibold text-sm">{{ r.title }}</span>
          </div>
          <div class="text-xs text-[var(--yolk-fg-muted)]">
            {{ r.authorName || '—' }}
            <span v-if="r.requestedForUsername">• Pour {{ r.requestedForUsername }}</span>
            <span v-if="r.autoApproved">• Auto-approuvé</span>
            <span v-if="r.reviewerNote">• Note : {{ r.reviewerNote }}</span>
          </div>
        </div>
        <YButton size="sm" variant="secondary" @click="removeReq(r.id)">
          <Trash2 class="h-3.5 w-3.5" />
        </YButton>
      </div>
    </div>

    <!-- Tab 3: Moderation Queue -->
    <div v-else class="space-y-2.5">
      <div
        v-if="pendingModeration.length === 0"
        class="rounded-2xl border border-dashed border-[var(--yolk-border)] p-10 text-center text-sm text-[var(--yolk-fg-muted)]"
      >
        Aucune requête en attente de modération.
      </div>
      <div
        v-for="r in pendingModeration"
        :key="r.id"
        class="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4"
      >
        <div class="space-y-1">
          <div class="flex items-center gap-2">
            <YBadge>{{ r.kind }}</YBadge>
            <YBadge tone="accent">{{ r.mediaMode }} / {{ r.language.toUpperCase() }}</YBadge>
            <span class="font-semibold text-sm">{{ r.title }}</span>
          </div>
          <div class="text-xs text-[var(--yolk-fg-muted)]">
            Demandé par <strong>{{ r.requestedForUsername || r.username }}</strong> • {{ r.authorName || '—' }}
          </div>
        </div>
        <div class="flex items-center gap-2">
          <YButton size="sm" @click="approve(r.id)">
            <Check class="h-3.5 w-3.5" />
            Approuver
          </YButton>
          <YButton size="sm" variant="danger" @click="decline(r.id)">
            <X class="h-3.5 w-3.5" />
            Refuser
          </YButton>
        </div>
      </div>
    </div>
  </div>
</template>
