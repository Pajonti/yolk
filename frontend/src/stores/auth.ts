import { computed, ref } from 'vue';
import { defineStore } from 'pinia';
import { apiRequest } from '@/api/client';
import type { AuthStatusResponse, Permission, UserSummary } from '@/api/types';
import { useThemeStore } from '@/stores/theme';

export const useAuthStore = defineStore('auth', () => {
  const status = ref<AuthStatusResponse | null>(null);
  const user = ref<UserSummary | null>(null);
  const publicSettings = ref<Record<string, unknown>>({});
  const bootstrapped = ref(false);
  const loading = ref(false);

  const isInitialized = computed(() => status.value?.initialized ?? true);
  const isAuthenticated = computed(() => user.value !== null);
  const isAdmin = computed(
    () =>
      user.value !== null &&
      (user.value.rolePreset === 'ROOT' ||
        user.value.rolePreset === 'ADMIN' ||
        user.value.permissions.includes('IS_ADMIN')),
  );
  const instanceName = computed(() => String(publicSettings.value['instance.name'] ?? 'Yolk'));
  const acquisitionEnabled = computed(() => publicSettings.value['acquisition.enabled'] !== false);
  const requestsEnabled = computed(() => publicSettings.value['requests.enabled'] !== false);
  const absAdapterEnabled = computed(() => publicSettings.value['abs.adapter_enabled'] !== false);
  const koboSyncEnabled = computed(() => publicSettings.value['kobo.sync_enabled'] !== false);
  const koreaderSyncEnabled = computed(() => publicSettings.value['koreader.sync_enabled'] !== false);
  const opdsEnabled = computed(() => publicSettings.value['opds.enabled'] !== false);
  const komgaEnabled = computed(() => publicSettings.value['komga.enabled'] !== false);
  const sharesPublicEnabled = computed(() => publicSettings.value['shares.public_enabled'] !== false);
  const rssOpenFeedsEnabled = computed(() => publicSettings.value['rss.open_feeds_enabled'] !== false);
  const einkLiteEnabled = computed(() => publicSettings.value['eink.lite_enabled'] !== false);
  const isRequesterOnly = computed(
    () => user.value !== null && user.value.rolePreset === 'REQUESTER' && !isAdmin.value,
  );

  function hasPermission(perm: Permission): boolean {
    if (!user.value) {
      return false;
    }
    return isAdmin.value || user.value.permissions.includes(perm);
  }

  async function bootstrap(): Promise<void> {
    loading.value = true;
    try {
      const [authStatus, pub] = await Promise.all([
        apiRequest<AuthStatusResponse>('/api/v1/auth/status'),
        apiRequest<Record<string, unknown>>('/api/v1/public-settings').catch(() => ({})),
      ]);
      status.value = authStatus;
      publicSettings.value = pub;

      if (authStatus.initialized) {
        try {
          const me = await apiRequest<UserSummary>('/api/v1/me');
          user.value = me;
          useThemeStore().applyFromUser(me);
        } catch {
          user.value = null;
        }
      } else {
        user.value = null;
      }
    } finally {
      bootstrapped.value = true;
      loading.value = false;
    }
  }

  async function setupRoot(payload: {
    username: string;
    displayName: string;
    email: string;
    password: string;
  }): Promise<UserSummary> {
    const created = await apiRequest<UserSummary>('/api/v1/setup', {
      method: 'POST',
      body: payload,
    });
    user.value = created;
    if (status.value) {
      status.value = { ...status.value, initialized: true };
    }
    useThemeStore().applyFromUser(created);
    return created;
  }

  async function login(username: string, password: string, rememberMe: boolean): Promise<UserSummary> {
    const loggedIn = await apiRequest<UserSummary>('/api/v1/auth/login', {
      method: 'POST',
      body: { username, password, rememberMe },
    });
    user.value = loggedIn;
    useThemeStore().applyFromUser(loggedIn);
    return loggedIn;
  }

  async function logout(allDevices = false): Promise<void> {
    try {
      await apiRequest<void>(`/api/v1/auth/logout?allDevices=${allDevices ? 'true' : 'false'}`, {
        method: 'POST',
      });
    } finally {
      user.value = null;
    }
  }

  async function refreshProfile(): Promise<void> {
    const me = await apiRequest<UserSummary>('/api/v1/me');
    user.value = me;
    useThemeStore().applyFromUser(me);
  }

  function clearLocalSession(): void {
    user.value = null;
  }

  return {
    status,
    user,
    publicSettings,
    bootstrapped,
    loading,
    isInitialized,
    isAuthenticated,
    isAdmin,
    instanceName,
    acquisitionEnabled,
    requestsEnabled,
    absAdapterEnabled,
    koboSyncEnabled,
    koreaderSyncEnabled,
    opdsEnabled,
    komgaEnabled,
    sharesPublicEnabled,
    rssOpenFeedsEnabled,
    einkLiteEnabled,
    isRequesterOnly,
    hasPermission,
    bootstrap,
    setupRoot,
    login,
    logout,
    refreshProfile,
    clearLocalSession,
  };
});
