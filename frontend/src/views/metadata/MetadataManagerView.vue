<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { Tags, Sparkles, GitMerge, Scissors, Pencil, Trash2, Plus, SlidersHorizontal } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import type { CustomFieldDefView, MetadataEntityItemView, SimilarClusterView } from '@/api/types';

const { t } = useI18n();
const toast = useToastStore();

const AXES = ['AUTHORS', 'NARRATORS', 'SERIES', 'CATEGORIES', 'TAGS', 'MOODS', 'PUBLISHERS', 'LANGUAGES'] as const;
type Axis = (typeof AXES)[number];

const activeTab = ref<'manager' | 'customFields'>('manager');
const activeAxis = ref<Axis>('AUTHORS');
const searchQuery = ref('');
const entities = ref<MetadataEntityItemView[]>([]);
const similarClusters = ref<SimilarClusterView[]>([]);
const selectedIds = ref<string[]>([]);

// Custom Fields state
const customFields = ref<CustomFieldDefView[]>([]);
const newField = reactive({
  slug: '',
  label: '',
  fieldType: 'TEXT' as CustomFieldDefView['fieldType'],
  description: '',
  enumOptionsCsv: '',
  showOnCard: false,
});

async function loadEntities(): Promise<void> {
  const qs = searchQuery.value.trim() ? `?q=${encodeURIComponent(searchQuery.value.trim())}` : '';
  entities.value = await apiRequest<MetadataEntityItemView[]>(`/api/v1/metadata-manager/${activeAxis.value}${qs}`);
  selectedIds.value = [];
}

async function runSelectSimilar(): Promise<void> {
  similarClusters.value = await apiRequest<SimilarClusterView[]>(
    `/api/v1/metadata-manager/${activeAxis.value}/similar?threshold=0.78`,
  );
  if (similarClusters.value.length === 0) {
    toast.push('Aucun doublon similaire trouvé sur cet axe', 'info');
  }
}

async function mergeCluster(cluster: SimilarClusterView): Promise<void> {
  const sources = cluster.members.filter((m) => m.id !== cluster.suggestedTarget.id).map((m) => m.id);
  const res = await apiRequest<{ affectedWorks: number }>(`/api/v1/metadata-manager/${activeAxis.value}/merge`, {
    method: 'POST',
    body: { targetId: cluster.suggestedTarget.id, sourceIds: sources },
  });
  toast.push(`Fusionné dans « ${cluster.suggestedTarget.name} » (${res.affectedWorks} œuvres)`, 'success');
  await Promise.all([loadEntities(), runSelectSimilar()]);
}

async function mergeSelected(): Promise<void> {
  if (selectedIds.value.length < 2) return;
  const [targetId, ...sourceIds] = selectedIds.value;
  await apiRequest(`/api/v1/metadata-manager/${activeAxis.value}/merge`, {
    method: 'POST',
    body: { targetId, sourceIds },
  });
  toast.push('Entités fusionnées', 'success');
  await loadEntities();
}

async function renameEntity(item: MetadataEntityItemView): Promise<void> {
  const next = window.prompt(`Renommer « ${item.name} » en :`, item.name);
  if (!next || !next.trim() || next.trim() === item.name) return;
  await apiRequest(`/api/v1/metadata-manager/${activeAxis.value}/rename`, {
    method: 'POST',
    body: { id: item.id, newName: next.trim() },
  });
  toast.push('Entité renommée', 'success');
  await loadEntities();
}

async function splitEntity(item: MetadataEntityItemView): Promise<void> {
  const raw = window.prompt(`Séparer « ${item.name} » — noms séparés par une virgule :`, item.name.replace(/&|\//g, ','));
  if (!raw) return;
  const names = raw.split(',').map((s) => s.trim()).filter(Boolean);
  if (names.length < 2) return;
  await apiRequest(`/api/v1/metadata-manager/${activeAxis.value}/split`, {
    method: 'POST',
    body: { id: item.id, newNames: names },
  });
  toast.push(`Séparé en ${names.length} entités`, 'success');
  await loadEntities();
}

async function deleteEntity(item: MetadataEntityItemView): Promise<void> {
  if (!window.confirm(`Supprimer « ${item.name} » ?`)) return;
  await apiRequest(`/api/v1/metadata-manager/${activeAxis.value}/${encodeURIComponent(item.id)}`, { method: 'DELETE' });
  toast.push('Entité supprimée', 'success');
  await loadEntities();
}

function toggleSelection(id: string): void {
  const set = new Set(selectedIds.value);
  if (set.has(id)) set.delete(id);
  else set.add(id);
  selectedIds.value = Array.from(set);
}

async function loadCustomFields(): Promise<void> {
  customFields.value = await apiRequest<CustomFieldDefView[]>('/api/v1/custom-fields');
}

async function createCustomField(): Promise<void> {
  if (!newField.label.trim()) return;
  try {
    await apiRequest('/api/v1/custom-fields', {
      method: 'POST',
      body: {
        slug: newField.slug.trim() || undefined,
        label: newField.label.trim(),
        fieldType: newField.fieldType,
        description: newField.description.trim() || null,
        enumOptions: newField.enumOptionsCsv.split(',').map((s) => s.trim()).filter(Boolean),
        showOnCard: newField.showOnCard,
      },
    });
    newField.slug = '';
    newField.label = '';
    newField.description = '';
    newField.enumOptionsCsv = '';
    toast.push('Champ personnalisé créé', 'success');
    await loadCustomFields();
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur création champ', 'danger');
  }
}

async function deleteCustomField(id: string): Promise<void> {
  if (!window.confirm('Supprimer ce champ personnalisé et toutes ses valeurs ?')) return;
  await apiRequest(`/api/v1/custom-fields/${id}`, { method: 'DELETE' });
  toast.push('Champ supprimé', 'success');
  await loadCustomFields();
}

onMounted(async () => {
  await Promise.all([loadEntities(), loadCustomFields()]);
});
</script>

<template>
  <div class="space-y-6">
    <div>
      <h1 class="text-2xl font-semibold tracking-tight flex items-center gap-2">
        <Tags class="h-6 w-6" :style="{ color: 'var(--yolk-accent-text)' }" />
        {{ t('metadataManager.title') }}
      </h1>
      <p class="text-sm text-[var(--yolk-fg-muted)]">{{ t('metadataManager.subtitle') }}</p>
    </div>

    <div class="flex gap-2 border-b border-[var(--yolk-border)] pb-2">
      <button
        type="button"
        class="rounded-lg px-3 py-1.5 text-sm font-medium cursor-pointer"
        :style="activeTab === 'manager' ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
        @click="activeTab = 'manager'"
      >
        <Tags class="h-3.5 w-3.5 inline mr-1" />
        {{ t('metadataManager.tabAxes') }}
      </button>
      <button
        type="button"
        class="rounded-lg px-3 py-1.5 text-sm font-medium cursor-pointer"
        :style="activeTab === 'customFields' ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' } : undefined"
        @click="activeTab = 'customFields'"
      >
        <SlidersHorizontal class="h-3.5 w-3.5 inline mr-1" />
        {{ t('metadataManager.tabCustomFields') }} ({{ customFields.length }})
      </button>
    </div>

    <!-- TAB 1: 8-AXIS METADATA MANAGER -->
    <div v-if="activeTab === 'manager'" class="space-y-4">
      <div class="flex flex-wrap gap-1.5">
        <YButton
          v-for="ax in AXES"
          :key="ax"
          size="sm"
          :variant="activeAxis === ax ? 'primary' : 'secondary'"
          @click="activeAxis = ax; similarClusters = []; loadEntities()"
        >
          {{ ax }}
        </YButton>
      </div>

      <div class="flex flex-wrap items-center gap-2">
        <input
          v-model="searchQuery"
          type="search"
          placeholder="Filtrer les entités..."
          class="yolk-input flex-1 min-w-[200px] rounded-lg px-3 py-1.5 text-sm"
          @input="loadEntities"
        />
        <YButton variant="secondary" @click="runSelectSimilar">
          <Sparkles class="h-4 w-4" /> Select Similar
        </YButton>
        <YButton v-if="selectedIds.length >= 2" @click="mergeSelected">
          <GitMerge class="h-4 w-4" /> Fusionner ({{ selectedIds.length }})
        </YButton>
      </div>

      <!-- Select Similar Suggestions -->
      <div v-if="similarClusters.length" class="rounded-xl border border-[var(--yolk-accent)] p-4 space-y-2 text-xs">
        <h2 class="font-semibold">Groupes similaires détectés ({{ similarClusters.length }})</h2>
        <div
          v-for="(cl, idx) in similarClusters"
          :key="idx"
          class="flex flex-wrap items-center justify-between gap-2 py-2 border-t border-[var(--yolk-border)]"
        >
          <div class="flex flex-wrap items-center gap-1.5">
            <YBadge tone="accent">{{ Math.round(cl.similarity * 100) }}%</YBadge>
            <span v-for="m in cl.members" :key="m.id" class="rounded bg-[var(--yolk-surface-subtle)] px-2 py-0.5">
              {{ m.name }} ({{ m.workCount }})
            </span>
          </div>
          <YButton size="sm" @click="mergeCluster(cl)">
            <GitMerge class="h-3.5 w-3.5" /> Fusionner dans « {{ cl.suggestedTarget.name }} »
          </YButton>
        </div>
      </div>

      <!-- Entity list -->
      <div class="rounded-xl yolk-surface divide-y divide-[var(--yolk-border)] text-xs">
        <div v-if="entities.length === 0" class="p-6 text-center text-[var(--yolk-fg-muted)]">Aucune entité sur cet axe.</div>
        <div v-for="item in entities" :key="item.id" class="flex flex-wrap items-center justify-between gap-2 px-4 py-2.5">
          <label class="flex items-center gap-2.5 cursor-pointer">
            <input type="checkbox" :checked="selectedIds.includes(item.id)" @change="toggleSelection(item.id)" />
            <span class="font-medium text-sm">{{ item.name }}</span>
            <YBadge tone="neutral">{{ item.workCount }} œuvre(s)</YBadge>
          </label>
          <div class="flex items-center gap-1.5">
            <YButton size="sm" variant="ghost" title="Renommer" @click="renameEntity(item)"><Pencil class="h-3.5 w-3.5" /></YButton>
            <YButton
              v-if="activeAxis !== 'PUBLISHERS' && activeAxis !== 'LANGUAGES'"
              size="sm"
              variant="ghost"
              title="Séparer"
              @click="splitEntity(item)"
            >
              <Scissors class="h-3.5 w-3.5" />
            </YButton>
            <YButton size="sm" variant="ghost" title="Supprimer" @click="deleteEntity(item)">
              <Trash2 class="h-3.5 w-3.5 text-[var(--yolk-danger-text)]" />
            </YButton>
          </div>
        </div>
      </div>
    </div>

    <!-- TAB 2: CUSTOM FIELDS SCHEMA BUILDER -->
    <div v-if="activeTab === 'customFields'" class="space-y-4">
      <form class="rounded-xl yolk-surface p-4 space-y-3 text-xs" @submit.prevent="createCustomField">
        <h2 class="text-sm font-semibold">Nouveau champ personnalisé</h2>
        <div class="grid gap-3 sm:grid-cols-4">
          <input v-model="newField.label" placeholder="Libellé (ex: Niveau lecture)" required class="yolk-input rounded-lg px-2.5 py-1.5 text-sm" />
          <input v-model="newField.slug" placeholder="slug (optionnel)" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm font-mono" />
          <select v-model="newField.fieldType" class="yolk-input rounded-lg px-2.5 py-1.5 text-sm font-mono">
            <option v-for="ft in ['TEXT', 'INT', 'FLOAT', 'BOOL', 'RATING', 'ENUM', 'DATE', 'MULTI_TEXT']" :key="ft" :value="ft">{{ ft }}</option>
          </select>
          <input
            v-if="newField.fieldType === 'ENUM'"
            v-model="newField.enumOptionsCsv"
            placeholder="Options CSV (ex: kids,teen,adult)"
            class="yolk-input rounded-lg px-2.5 py-1.5 text-sm"
          />
          <input
            v-else
            v-model="newField.description"
            placeholder="Description"
            class="yolk-input rounded-lg px-2.5 py-1.5 text-sm"
          />
        </div>
        <div class="flex items-center justify-between">
          <label class="flex items-center gap-2">
            <input v-model="newField.showOnCard" type="checkbox" />
            <span>Afficher sur les cartes catalogue</span>
          </label>
          <YButton size="sm" type="submit"><Plus class="h-3.5 w-3.5" /> Créer le champ</YButton>
        </div>
      </form>

      <div class="rounded-xl yolk-surface divide-y divide-[var(--yolk-border)] text-xs">
        <div v-if="customFields.length === 0" class="p-6 text-center text-[var(--yolk-fg-muted)]">Aucun champ personnalisé défini.</div>
        <div v-for="cf in customFields" :key="cf.id" class="flex flex-wrap items-center justify-between gap-2 px-4 py-3">
          <div>
            <div class="font-medium text-sm">
              {{ cf.label }}
              <span class="font-mono text-xs text-[var(--yolk-fg-muted)] ml-1">custom.{{ cf.slug }}</span>
            </div>
            <div class="text-[var(--yolk-fg-muted)]">
              Type : <strong>{{ cf.fieldType }}</strong>
              <span v-if="cf.enumOptions.length"> · Options : {{ cf.enumOptions.join(', ') }}</span>
            </div>
          </div>
          <YButton size="sm" variant="ghost" @click="deleteCustomField(cf.id)">
            <Trash2 class="h-3.5 w-3.5 text-[var(--yolk-danger-text)]" />
          </YButton>
        </div>
      </div>
    </div>
  </div>
</template>
