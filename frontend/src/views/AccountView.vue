<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue';
import { RouterLink, useRouter } from 'vue-router';
import { useI18n } from 'vue-i18n';
import { Monitor, Trash2, Smartphone, Copy, Tablet, QrCode, ExternalLink } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YSwitch from '@/components/ui/YSwitch.vue';
import YBadge from '@/components/ui/YBadge.vue';
import { useAuthStore } from '@/stores/auth';
import { useThemeStore } from '@/stores/theme';
import { useToastStore } from '@/stores/toast';
import { apiRequest, ApiError } from '@/api/client';
import { ACCENT_SWATCHES, type AccentName, type ThemeMode } from '@/theme/palettes';
import type { SessionView } from '@/api/types';

const { t } = useI18n();
const router = useRouter();
const auth = useAuthStore();
const theme = useThemeStore();
const toast = useToastStore();

const profile = reactive({
  displayName: auth.user?.displayName ?? '',
  email: auth.user?.email ?? '',
});

const pwd = reactive({
  currentPassword: '',
  newPassword: '',
});

const sessions = ref<SessionView[]>([]);
const savingProfile = ref(false);
const savingPwd = ref(false);
const loadingSessions = ref(false);

async function loadSessions(): Promise<void> {
  loadingSessions.value = true;
  try {
    sessions.value = await apiRequest<SessionView[]>('/api/v1/me/sessions');
  } finally {
    loadingSessions.value = false;
  }
}

onMounted(() => {
  if (auth.user) {
    profile.displayName = auth.user.displayName;
    profile.email = auth.user.email ?? '';
  }
  void loadSessions();
});

async function saveProfileAndPrefs(): Promise<void> {
  savingProfile.value = true;
  try {
    await apiRequest('/api/v1/me', {
      method: 'PATCH',
      body: {
        displayName: profile.displayName,
        email: profile.email,
        locale: theme.locale,
        theme: theme.theme,
        themeAccent: theme.accent,
        oledDark: theme.oledDark,
        uiFont: theme.uiFont,
      },
    });
    await auth.refreshProfile();
    toast.push(t('common.saved'), 'success');
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  } finally {
    savingProfile.value = false;
  }
}

async function submitPassword(): Promise<void> {
  savingPwd.value = true;
  try {
    await apiRequest('/api/v1/me/password', {
      method: 'POST',
      body: {
        currentPassword: pwd.currentPassword,
        newPassword: pwd.newPassword,
      },
    });
    pwd.currentPassword = '';
    pwd.newPassword = '';
    toast.push(t('account.passwordChanged'), 'success');
    await loadSessions();
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  } finally {
    savingPwd.value = false;
  }
}

async function revokeSession(id: string): Promise<void> {
  try {
    await apiRequest(`/api/v1/me/sessions/${id}`, { method: 'DELETE' });
    await loadSessions();
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  }
}

async function logoutAll(): Promise<void> {
  await auth.logout(true);
  await router.push({ name: 'login' });
}

const themeModes: ThemeMode[] = ['light', 'dark', 'system'];
const accentKeys = Object.keys(ACCENT_SWATCHES) as AccentName[];
const absServerUrl = typeof window !== 'undefined' ? `${window.location.origin}/abs` : '/abs';

async function copyAbsUrl(): Promise<void> {
  try {
    await navigator.clipboard.writeText(absServerUrl);
    toast.push(t('common.copied'), 'success');
  } catch {
    toast.push(absServerUrl, 'info');
  }
}
</script>

<template>
  <div class="space-y-6 max-w-3xl">
    <h1 class="text-2xl font-semibold tracking-tight">{{ t('account.title') }}</h1>

    <!-- Profile & Appearance -->
    <form class="rounded-xl yolk-surface p-6 space-y-6" @submit.prevent="saveProfileAndPrefs">
      <div class="space-y-4">
        <h2 class="text-base font-semibold">{{ t('account.profileSection') }}</h2>
        <div class="grid gap-4 sm:grid-cols-2">
          <div>
            <label for="acc-display" class="block text-sm font-medium mb-1">{{ t('account.displayName') }}</label>
            <input id="acc-display" v-model="profile.displayName" type="text" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
          </div>
          <div>
            <label for="acc-email" class="block text-sm font-medium mb-1">{{ t('account.email') }}</label>
            <input id="acc-email" v-model="profile.email" type="email" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
          </div>
        </div>
      </div>

      <div class="border-t border-[var(--yolk-border)] pt-5 space-y-4">
        <h2 class="text-base font-semibold">{{ t('account.appearanceSection') }}</h2>

        <div>
          <span class="block text-sm font-medium mb-2">{{ t('theme.mode') }}</span>
          <div class="inline-flex rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] p-1 gap-1">
            <button
              v-for="mode in themeModes"
              :key="mode"
              type="button"
              class="rounded-md px-3 py-1.5 text-sm font-medium transition-colors cursor-pointer"
              :style="
                theme.theme === mode
                  ? { backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' }
                  : undefined
              "
              @click="theme.setTheme(mode)"
            >
              {{ t(`theme.${mode}`) }}
            </button>
          </div>
        </div>

        <label class="flex items-center justify-between gap-4 text-sm">
          <span>{{ t('theme.oled') }}</span>
          <YSwitch
            :model-value="theme.oledDark"
            :aria-label="t('theme.oled')"
            @update:model-value="theme.setOledDark($event)"
          />
        </label>

        <div>
          <span class="block text-sm font-medium mb-2">{{ t('theme.accent') }}</span>
          <div class="flex flex-wrap gap-2">
            <button
              v-for="key in accentKeys"
              :key="key"
              type="button"
              class="inline-flex items-center gap-2 rounded-lg border px-3 py-1.5 text-sm cursor-pointer transition-colors"
              :style="
                theme.accent === key
                  ? { borderColor: 'var(--yolk-accent)', backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }
                  : { borderColor: 'var(--yolk-border)' }
              "
              @click="theme.setAccent(key)"
            >
              <span class="h-3 w-3 rounded-full" :style="{ backgroundColor: ACCENT_SWATCHES[key].hex }" />
              {{ t(ACCENT_SWATCHES[key].labelKey) }}
            </button>
          </div>
        </div>

        <label class="flex items-center justify-between gap-4 text-sm">
          <span>{{ t('theme.fontAtkinson') }}</span>
          <YSwitch
            :model-value="theme.uiFont === 'atkinson'"
            :aria-label="t('theme.fontAtkinson')"
            @update:model-value="theme.setUiFont($event ? 'atkinson' : 'default')"
          />
        </label>

        <div>
          <label for="acc-locale" class="block text-sm font-medium mb-1">{{ t('account.locale') }}</label>
          <select
            id="acc-locale"
            :value="theme.locale"
            class="yolk-input rounded-lg px-3 py-2 text-sm"
            @change="theme.setLocale(($event.target as HTMLSelectElement).value as 'fr' | 'en')"
          >
            <option value="fr">Français</option>
            <option value="en">English</option>
          </select>
        </div>
      </div>

      <div class="flex justify-end">
        <YButton type="submit" :loading="savingProfile">{{ t('common.save') }}</YButton>
      </div>
    </form>

    <!-- Password change -->
    <form class="rounded-xl yolk-surface p-6 space-y-4" @submit.prevent="submitPassword">
      <h2 class="text-base font-semibold">{{ t('account.passwordSection') }}</h2>
      <div class="grid gap-4 sm:grid-cols-2">
        <div>
          <label for="pwd-current" class="block text-sm font-medium mb-1">{{ t('account.currentPassword') }}</label>
          <input
            id="pwd-current"
            v-model="pwd.currentPassword"
            type="password"
            autocomplete="current-password"
            class="yolk-input w-full rounded-lg px-3 py-2 text-sm"
          />
        </div>
        <div>
          <label for="pwd-new" class="block text-sm font-medium mb-1">{{ t('account.newPassword') }}</label>
          <input
            id="pwd-new"
            v-model="pwd.newPassword"
            type="password"
            required
            minlength="8"
            autocomplete="new-password"
            class="yolk-input w-full rounded-lg px-3 py-2 text-sm"
          />
        </div>
      </div>
      <div class="flex justify-end">
        <YButton type="submit" variant="secondary" :loading="savingPwd">{{ t('account.changePassword') }}</YButton>
      </div>
    </form>

    <!-- Audiobookshelf Mobile Apps Connection Card (/abs) -->
    <section
      v-if="auth.absAdapterEnabled && !auth.isRequesterOnly && auth.hasPermission('CAN_LISTEN')"
      class="rounded-xl yolk-surface p-6 space-y-3"
    >
      <div class="flex items-center gap-2">
        <Smartphone class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
        <h2 class="text-base font-semibold">Applications mobiles Audiobookshelf (Plappa, ShelfPlayer, Lissen, AudioBooth)</h2>
      </div>
      <p class="text-xs text-[var(--yolk-fg-muted)]">
        Connectez vos clients iOS/Android tiers directement à Yolk en renseignant l'URL ci-dessous et vos identifiants habituels :
      </p>
      <div class="flex items-center gap-2">
        <code class="flex-1 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] px-3 py-2 text-xs font-mono truncate">
          {{ absServerUrl }}
        </code>
        <YButton size="sm" variant="secondary" @click="copyAbsUrl">
          <Copy class="h-3.5 w-3.5" />
          {{ t('common.copy') }}
        </YButton>
      </div>
    </section>

    <!-- E-Readers, Protocols & E-Ink QR Remote Login Shortcut -->
    <section v-if="!auth.isRequesterOnly" class="rounded-xl yolk-surface p-6 space-y-3">
      <div class="flex items-center gap-2">
        <Tablet class="h-4 w-4" :style="{ color: 'var(--yolk-accent-text)' }" />
        <h2 class="text-base font-semibold">Liseuses, Protocoles &amp; Mode E-Ink</h2>
      </div>
      <p class="text-xs text-[var(--yolk-fg-muted)]">
        Configurez Kobo Sync, KOReader, OPDS 1.2, Komga API, Send-to-eReader, Hardcover.app, vos flux RSS ouverts, ou approuvez une liseuse E-Ink par QR Code.
      </p>
      <div class="flex flex-wrap gap-2">
        <RouterLink to="/protocols">
          <YButton size="sm" variant="secondary">
            <Tablet class="h-3.5 w-3.5" />
            Gérer liseuses &amp; protocoles
          </YButton>
        </RouterLink>
        <RouterLink v-if="auth.einkLiteEnabled" to="/account/remote-approve">
          <YButton size="sm" variant="secondary">
            <QrCode class="h-3.5 w-3.5" />
            Approuver une liseuse (QR)
          </YButton>
        </RouterLink>
        <a v-if="auth.einkLiteEnabled" href="/lite" target="_blank" rel="noopener">
          <YButton size="sm" variant="secondary">
            <ExternalLink class="h-3.5 w-3.5" />
            {{ t('protocols.einkLite') }}
          </YButton>
        </a>
      </div>
    </section>

    <!-- Active sessions -->
    <section class="rounded-xl yolk-surface p-6 space-y-4">
      <div class="flex items-center justify-between gap-4">
        <h2 class="text-base font-semibold">{{ t('account.sessionsSection') }}</h2>
        <YButton variant="danger" size="sm" @click="logoutAll">{{ t('account.revokeAll') }}</YButton>
      </div>

      <div v-if="loadingSessions" class="text-sm text-[var(--yolk-fg-muted)]">{{ t('common.loading') }}</div>
      <p v-else-if="sessions.length === 0" class="text-sm text-[var(--yolk-fg-muted)]">{{ t('account.noSessions') }}</p>
      <ul v-else class="divide-y divide-[var(--yolk-border)]">
        <li v-for="s in sessions" :key="s.id" class="flex items-center justify-between gap-4 py-3">
          <div class="flex items-start gap-3 min-w-0">
            <Monitor class="h-4 w-4 mt-0.5 shrink-0 text-[var(--yolk-fg-muted)]" />
            <div class="min-w-0">
              <div class="flex items-center gap-2 text-sm font-medium">
                <span class="truncate">{{ s.deviceLabel || 'Browser' }}</span>
                <YBadge v-if="s.current" tone="accent">{{ t('account.currentDevice') }}</YBadge>
              </div>
              <div class="text-xs text-[var(--yolk-fg-muted)] tabular-nums truncate">
                {{ s.ipAddress ?? '—' }} · {{ new Date(s.createdAt).toLocaleString() }}
              </div>
            </div>
          </div>
          <YButton v-if="!s.current" variant="ghost" size="sm" @click="revokeSession(s.id)">
            <Trash2 class="h-4 w-4" />
            {{ t('account.revoke') }}
          </YButton>
        </li>
      </ul>
    </section>
  </div>
</template>
