<script setup lang="ts">
import { ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { useI18n } from 'vue-i18n';
import { KeyRound, LogIn } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YSwitch from '@/components/ui/YSwitch.vue';
import { useAuthStore } from '@/stores/auth';
import { ApiError } from '@/api/client';

const { t } = useI18n();
const route = useRoute();
const router = useRouter();
const auth = useAuthStore();

const username = ref('');
const password = ref('');
const rememberMe = ref(true);
const submitting = ref(false);
const errorMsg = ref('');

async function submit(): Promise<void> {
  errorMsg.value = '';
  submitting.value = true;
  try {
    await auth.login(username.value.trim(), password.value, rememberMe.value);
    const redirect = typeof route.query.redirect === 'string' && route.query.redirect.startsWith('/')
      ? route.query.redirect
      : '/';
    await router.replace(redirect);
  } catch (err) {
    errorMsg.value = err instanceof ApiError ? err.detail : String(err);
  } finally {
    submitting.value = false;
  }
}

function startOidc(): void {
  window.location.href = '/api/v1/auth/oidc/login';
}
</script>

<template>
  <div class="min-h-screen flex items-center justify-center bg-[var(--yolk-bg)] p-4">
    <div class="w-full max-w-sm rounded-2xl yolk-surface p-7">
      <div class="flex items-center gap-3">
        <span
          class="flex h-10 w-10 items-center justify-center rounded-xl"
          :style="{ backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' }"
        >
          <LogIn class="h-5 w-5" />
        </span>
        <div>
          <h1 class="text-xl font-semibold tracking-tight text-[var(--yolk-fg)]">
            {{ t('login.title') }}
          </h1>
          <p class="text-sm text-[var(--yolk-fg-muted)]">{{ t('login.subtitle') }}</p>
        </div>
      </div>

      <div v-if="auth.status?.oidcEnabled" class="mt-6">
        <YButton variant="secondary" class="w-full" @click="startOidc">
          <KeyRound class="h-4 w-4" />
          {{ auth.status.oidcButtonLabel || 'SSO' }}
        </YButton>
      </div>

      <p
        v-if="auth.status?.ssoOnly"
        class="mt-4 rounded-lg px-3 py-2 text-sm"
        :style="{ backgroundColor: 'var(--yolk-warning-bg)', color: 'var(--yolk-warning-text)' }"
      >
        {{ t('login.ssoOnlyNotice') }}
      </p>

      <template v-else>
        <div v-if="auth.status?.oidcEnabled" class="my-5 flex items-center gap-3 text-xs text-[var(--yolk-fg-muted)]">
          <span class="h-px flex-1 bg-[var(--yolk-border)]" />
          <span>{{ t('login.or') }}</span>
          <span class="h-px flex-1 bg-[var(--yolk-border)]" />
        </div>

        <form class="mt-5 space-y-4" @submit.prevent="submit">
          <div>
            <label for="login-username" class="block text-sm font-medium mb-1">
              {{ t('login.username') }}
            </label>
            <input
              id="login-username"
              v-model="username"
              type="text"
              required
              autocomplete="username"
              class="yolk-input w-full rounded-lg px-3 py-2 text-sm"
            />
          </div>

          <div>
            <label for="login-password" class="block text-sm font-medium mb-1">
              {{ t('login.password') }}
            </label>
            <input
              id="login-password"
              v-model="password"
              type="password"
              required
              autocomplete="current-password"
              class="yolk-input w-full rounded-lg px-3 py-2 text-sm"
            />
          </div>

          <label class="flex items-center justify-between gap-3 text-sm text-[var(--yolk-fg-muted)]">
            <span>{{ t('login.rememberMe') }}</span>
            <YSwitch v-model="rememberMe" :aria-label="t('login.rememberMe')" />
          </label>

          <p
            v-if="errorMsg"
            role="alert"
            class="rounded-lg px-3 py-2 text-sm"
            :style="{ backgroundColor: 'var(--yolk-danger-bg)', color: 'var(--yolk-danger-text)' }"
          >
            {{ errorMsg }}
          </p>

          <YButton type="submit" :loading="submitting" class="w-full">
            {{ t('login.submit') }}
          </YButton>
        </form>
      </template>
    </div>
  </div>
</template>
