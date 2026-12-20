<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { useRoute } from 'vue-router';
import { useI18n } from 'vue-i18n';
import { QrCode, CheckCircle2 } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import { apiRequest, ApiError } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import type { RemoteApproveResponse } from '@/api/types';

const { t } = useI18n();
const route = useRoute();
const toast = useToastStore();

const code = ref('');
const submitting = ref(false);
const approved = ref<RemoteApproveResponse | null>(null);

onMounted(() => {
  const q = route.query.code;
  if (typeof q === 'string' && q.trim()) {
    code.value = q.trim().toUpperCase();
  }
});

async function submitApprove(): Promise<void> {
  const cleaned = code.value.trim().toUpperCase();
  if (!cleaned) return;
  submitting.value = true;
  try {
    approved.value = await apiRequest<RemoteApproveResponse>('/api/v1/auth/remote/approve', {
      method: 'POST',
      body: { code: cleaned },
    });
    toast.push('Connexion de la liseuse approuvée !', 'success');
  } catch (e) {
    toast.push(e instanceof ApiError ? e.detail : String(e), 'danger');
  } finally {
    submitting.value = false;
  }
}
</script>

<template>
  <div class="max-w-lg mx-auto py-8">
    <div class="rounded-xl yolk-surface p-6 space-y-5">
      <div class="flex items-center gap-3">
        <QrCode class="h-7 w-7 shrink-0" :style="{ color: 'var(--yolk-accent-text)' }" />
        <div>
          <h1 class="text-xl font-semibold tracking-tight">{{ t('protocols.remoteApproveTitle') }}</h1>
          <p class="text-xs text-[var(--yolk-fg-muted)] mt-0.5">{{ t('protocols.remoteApproveSubtitle') }}</p>
        </div>
      </div>

      <div v-if="approved" class="rounded-lg border border-[var(--yolk-accent)] p-4 space-y-2 text-sm">
        <div class="flex items-center gap-2 font-semibold" :style="{ color: 'var(--yolk-accent-text)' }">
          <CheckCircle2 class="h-5 w-5" />
          Session approuvée pour {{ approved.deviceLabel || 'votre liseuse' }} !
        </div>
        <p class="text-xs text-[var(--yolk-fg-muted)]">
          Code <code class="font-mono font-bold">{{ approved.code }}</code> validé. Touchez « Continuer » sur votre liseuse pour accéder au catalogue E-Ink.
        </p>
      </div>

      <form v-else class="space-y-4" @submit.prevent="submitApprove">
        <div class="space-y-1.5">
          <label for="remote-code" class="block text-xs font-medium uppercase tracking-wider text-[var(--yolk-fg-muted)]">
            Code à 6 caractères
          </label>
          <input
            id="remote-code"
            v-model="code"
            required
            maxlength="8"
            placeholder="A7K9M2"
            class="yolk-input w-full rounded-lg px-4 py-3 text-center text-2xl font-mono font-bold tracking-[0.35em] uppercase"
          />
        </div>
        <YButton type="submit" class="w-full justify-center" :loading="submitting">
          Approuver cette liseuse
        </YButton>
      </form>
    </div>
  </div>
</template>
