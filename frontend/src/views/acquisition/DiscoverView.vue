<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { Compass, Plus, EyeOff, UserX } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { apiRequest } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import type { RecommendationView } from '@/api/types';

const { t } = useI18n();
const toast = useToastStore();

const items = ref<RecommendationView[]>([]);
const loading = ref(false);

async function loadDiscover(): Promise<void> {
  loading.value = true;
  try {
    items.value = await apiRequest<RecommendationView[]>('/api/v1/acquisition/discover');
  } catch (err) {
    toast.push(err instanceof Error ? err.message : 'Erreur chargement recommandations', 'danger');
  } finally {
    loading.value = false;
  }
}

async function addAndMonitor(rec: RecommendationView): Promise<void> {
  try {
    await apiRequest('/api/v1/requests', {
      method: 'POST',
      body: {
        kind: 'BOOK',
        foreignId: rec.foreignId,
        provider: rec.provider,
        title: rec.title,
        authorName: rec.authorName,
        coverUrl: rec.coverUrl,
        mediaMode: 'EBOOK',
        language: rec.language || 'fr',
      },
    });
    toast.push(`"${rec.title}" ajouté et surveillé`, 'success');
    await dismiss('WORK', rec.id);
  } catch (err) {
    toast.push(err instanceof Error ? err.message : "Impossible d'ajouter le livre", 'danger');
  }
}

async function dismiss(targetType: 'WORK' | 'AUTHOR', targetKey: string): Promise<void> {
  await apiRequest('/api/v1/acquisition/discover/dismiss', {
    method: 'POST',
    body: { targetType, targetKey },
  });
  await loadDiscover();
}

onMounted(() => void loadDiscover());
</script>

<template>
  <div class="space-y-6">
    <div>
      <h1 class="text-2xl font-semibold tracking-tight">{{ t('acquisition.discoverTitle') }}</h1>
      <p class="text-sm text-[var(--yolk-fg-muted)]">
        Recommandations issues de vos Import Lists et sources externes — ajoutez au suivi ou masquez en 1 clic.
      </p>
    </div>

    <div
      v-if="!loading && items.length === 0"
      class="rounded-2xl border border-dashed border-[var(--yolk-border)] p-10 text-center text-sm text-[var(--yolk-fg-muted)]"
    >
      <Compass class="h-6 w-6 mx-auto mb-2 opacity-60" />
      Aucune recommandation disponible. Synchronisez une Import List dans Config Acquisition.
    </div>

    <div v-else class="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
      <div
        v-for="rec in items"
        :key="rec.id"
        class="rounded-2xl border border-[var(--yolk-border)] bg-[var(--yolk-surface)] p-4 flex flex-col justify-between gap-3"
      >
        <div class="space-y-1.5">
          <div class="flex items-start justify-between gap-2">
            <h2 class="font-semibold text-base leading-snug">{{ rec.title }}</h2>
            <YBadge>{{ rec.provider }}</YBadge>
          </div>
          <div class="text-xs text-[var(--yolk-fg-muted)]">
            {{ rec.authorName || 'Auteur inconnu' }}
            <span v-if="rec.publishedYear">• {{ rec.publishedYear }}</span>
            <span v-if="rec.language">• {{ rec.language.toUpperCase() }}</span>
          </div>
          <p v-if="rec.reason" class="text-xs text-[var(--yolk-fg-muted)]">{{ rec.reason }}</p>
        </div>

        <div class="flex flex-wrap items-center gap-2 pt-2 border-t border-[var(--yolk-border)]">
          <YButton size="sm" @click="addAndMonitor(rec)">
            <Plus class="h-3.5 w-3.5" />
            Surveiller
          </YButton>
          <YButton size="sm" variant="secondary" @click="dismiss('WORK', rec.id)">
            <EyeOff class="h-3.5 w-3.5" />
            Masquer
          </YButton>
          <YButton v-if="rec.authorName" size="sm" variant="secondary" @click="dismiss('AUTHOR', rec.authorName)">
            <UserX class="h-3.5 w-3.5" />
            Masquer l'auteur
          </YButton>
        </div>
      </div>
    </div>
  </div>
</template>
