<script setup lang="ts">
import { ref } from 'vue';
import { useRouter } from 'vue-router';
import { useI18n } from 'vue-i18n';
import { ShieldCheck } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import { useAuthStore } from '@/stores/auth';
import { ApiError } from '@/api/client';

const { t } = useI18n();
const router = useRouter();
const auth = useAuthStore();

const username = ref('admin');
const displayName = ref('Administrateur');
const email = ref('');
const password = ref('');
const confirmPassword = ref('');
const submitting = ref(false);
const errorMsg = ref('');

async function submit(): Promise<void> {
  errorMsg.value = '';
  if (password.value !== confirmPassword.value) {
    errorMsg.value = t('setup.passwordMismatch');
    return;
  }
  submitting.value = true;
  try {
    await auth.setupRoot({
      username: username.value.trim(),
      displayName: displayName.value.trim(),
      email: email.value.trim(),
      password: password.value,
    });
    await router.replace({ name: 'dashboard' });
  } catch (err) {
    errorMsg.value = err instanceof ApiError ? err.detail : String(err);
  } finally {
    submitting.value = false;
  }
}
</script>

<template>
  <div class="min-h-screen flex items-center justify-center bg-[var(--yolk-bg)] p-4">
    <div class="w-full max-w-md rounded-2xl yolk-surface p-7">
      <div class="flex items-center gap-3">
        <span
          class="flex h-10 w-10 items-center justify-center rounded-xl"
          :style="{ backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' }"
        >
          <ShieldCheck class="h-5 w-5" />
        </span>
        <div>
          <h1 class="text-xl font-semibold tracking-tight text-[var(--yolk-fg)]">
            {{ t('setup.title') }}
          </h1>
          <p class="text-sm text-[var(--yolk-fg-muted)]">{{ t('setup.subtitle') }}</p>
        </div>
      </div>

      <form class="mt-6 space-y-4" @submit.prevent="submit">
        <div>
          <label for="setup-username" class="block text-sm font-medium mb-1">
            {{ t('setup.username') }}
          </label>
          <input
            id="setup-username"
            v-model="username"
            type="text"
            required
            minlength="2"
            maxlength="64"
            autocomplete="username"
            class="yolk-input w-full rounded-lg px-3 py-2 text-sm"
          />
        </div>

        <div>
          <label for="setup-display" class="block text-sm font-medium mb-1">
            {{ t('setup.displayName') }}
          </label>
          <input
            id="setup-display"
            v-model="displayName"
            type="text"
            class="yolk-input w-full rounded-lg px-3 py-2 text-sm"
          />
        </div>

        <div>
          <label for="setup-email" class="block text-sm font-medium mb-1">
            {{ t('setup.email') }}
          </label>
          <input
            id="setup-email"
            v-model="email"
            type="email"
            autocomplete="email"
            class="yolk-input w-full rounded-lg px-3 py-2 text-sm"
          />
        </div>

        <div>
          <label for="setup-password" class="block text-sm font-medium mb-1">
            {{ t('setup.password') }}
          </label>
          <input
            id="setup-password"
            v-model="password"
            type="password"
            required
            minlength="8"
            autocomplete="new-password"
            class="yolk-input w-full rounded-lg px-3 py-2 text-sm"
          />
        </div>

        <div>
          <label for="setup-confirm" class="block text-sm font-medium mb-1">
            {{ t('setup.confirmPassword') }}
          </label>
          <input
            id="setup-confirm"
            v-model="confirmPassword"
            type="password"
            required
            minlength="8"
            autocomplete="new-password"
            class="yolk-input w-full rounded-lg px-3 py-2 text-sm"
          />
        </div>

        <p
          v-if="errorMsg"
          role="alert"
          class="rounded-lg px-3 py-2 text-sm"
          :style="{ backgroundColor: 'var(--yolk-danger-bg)', color: 'var(--yolk-danger-text)' }"
        >
          {{ errorMsg }}
        </p>

        <YButton type="submit" :loading="submitting" class="w-full">
          {{ t('setup.submit') }}
        </YButton>
      </form>
    </div>
  </div>
</template>
