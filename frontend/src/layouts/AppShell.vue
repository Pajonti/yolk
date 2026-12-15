<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue';
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router';
import { useI18n } from 'vue-i18n';
import {
  LayoutDashboard,
  UserCircle,
  Users,
  Settings,
  LogOut,
  Search,
  Menu,
  X,
  BookOpen,
  Headphones,
  Wifi,
  WifiOff,
} from 'lucide-vue-next';
import { useAuthStore } from '@/stores/auth';
import { useRealtimeStore } from '@/stores/realtime';
import { useToastStore } from '@/stores/toast';
import CommandPalette from '@/components/CommandPalette.vue';

const { t } = useI18n();
const route = useRoute();
const router = useRouter();
const auth = useAuthStore();
const realtime = useRealtimeStore();
const toast = useToastStore();

const mobileMenuOpen = ref(false);
const paletteOpen = ref(false);

let unsubscribeWs: (() => void) | null = null;

function onKeyDown(e: KeyboardEvent): void {
  if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault();
    paletteOpen.value = !paletteOpen.value;
  }
}

onMounted(() => {
  window.addEventListener('keydown', onKeyDown);
  realtime.connect();
  unsubscribeWs = realtime.subscribe((msg) => {
    if (msg.type === 'SESSION_REVOKED') {
      toast.push(t('app.sessionRevoked'), 'warning', 6000);
      auth.clearLocalSession();
      realtime.disconnect();
      void router.push({ name: 'login' });
    }
  });
});

onUnmounted(() => {
  window.removeEventListener('keydown', onKeyDown);
  unsubscribeWs?.();
  realtime.disconnect();
});

async function handleLogout(): Promise<void> {
  realtime.disconnect();
  await auth.logout(false);
  await router.push({ name: 'login' });
}

function isNavActive(name: string): boolean {
  return route.name === name;
}
</script>

<template>
  <div class="min-h-screen flex flex-col bg-[var(--yolk-bg)] text-[var(--yolk-fg)]">
    <div class="flex flex-1 min-h-0">
      <!-- Desktop Sidebar -->
      <aside
        class="hidden md:flex md:w-60 md:flex-col shrink-0 border-r border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)]"
      >
        <div class="flex h-14 items-center gap-2.5 border-b border-[var(--yolk-border)] px-4">
          <span
            class="flex h-8 w-8 items-center justify-center rounded-lg"
            :style="{ backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' }"
            aria-hidden="true"
          >
            <svg viewBox="0 0 24 24" class="h-5 w-5" fill="none">
              <circle cx="12" cy="12" r="8" fill="currentColor" opacity="0.22" />
              <circle cx="12" cy="12" r="4.5" fill="currentColor" />
            </svg>
          </span>
          <div class="min-w-0">
            <div class="truncate text-sm font-semibold tracking-tight">{{ auth.instanceName }}</div>
            <div class="truncate text-[11px] text-[var(--yolk-fg-muted)] tabular-nums">
              v{{ auth.status?.version ?? '0.1.0' }}
            </div>
          </div>
        </div>

        <nav class="flex-1 space-y-1 p-3" aria-label="Main navigation">
          <RouterLink
            :to="{ name: 'dashboard' }"
            class="flex items-center gap-2.5 rounded-lg px-3 py-2 text-sm font-medium transition-colors"
            :style="
              isNavActive('dashboard')
                ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }
                : undefined
            "
            :class="!isNavActive('dashboard') ? 'text-[var(--yolk-fg-muted)] hover:bg-[var(--yolk-surface)] hover:text-[var(--yolk-fg)]' : ''"
          >
            <LayoutDashboard class="h-4 w-4 shrink-0" />
            {{ t('nav.dashboard') }}
          </RouterLink>

          <RouterLink
            :to="{ name: 'account' }"
            class="flex items-center gap-2.5 rounded-lg px-3 py-2 text-sm font-medium transition-colors"
            :style="
              isNavActive('account')
                ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }
                : undefined
            "
            :class="!isNavActive('account') ? 'text-[var(--yolk-fg-muted)] hover:bg-[var(--yolk-surface)] hover:text-[var(--yolk-fg)]' : ''"
          >
            <UserCircle class="h-4 w-4 shrink-0" />
            {{ t('nav.account') }}
          </RouterLink>

          <template v-if="auth.isAdmin">
            <div class="pt-4 pb-1 px-3 text-[11px] font-semibold uppercase tracking-wider text-[var(--yolk-fg-muted)]">
              Admin
            </div>

            <RouterLink
              :to="{ name: 'admin-users' }"
              class="flex items-center gap-2.5 rounded-lg px-3 py-2 text-sm font-medium transition-colors"
              :style="
                isNavActive('admin-users')
                  ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }
                  : undefined
              "
              :class="!isNavActive('admin-users') ? 'text-[var(--yolk-fg-muted)] hover:bg-[var(--yolk-surface)] hover:text-[var(--yolk-fg)]' : ''"
            >
              <Users class="h-4 w-4 shrink-0" />
              {{ t('nav.adminUsers') }}
            </RouterLink>

            <RouterLink
              :to="{ name: 'admin-settings' }"
              class="flex items-center gap-2.5 rounded-lg px-3 py-2 text-sm font-medium transition-colors"
              :style="
                isNavActive('admin-settings')
                  ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }
                  : undefined
              "
              :class="!isNavActive('admin-settings') ? 'text-[var(--yolk-fg-muted)] hover:bg-[var(--yolk-surface)] hover:text-[var(--yolk-fg)]' : ''"
            >
              <Settings class="h-4 w-4 shrink-0" />
              {{ t('nav.adminSettings') }}
            </RouterLink>

            <a
              href="/api/docs"
              target="_blank"
              rel="noopener"
              class="flex items-center gap-2.5 rounded-lg px-3 py-2 text-sm font-medium text-[var(--yolk-fg-muted)] hover:bg-[var(--yolk-surface)] hover:text-[var(--yolk-fg)] transition-colors"
            >
              <BookOpen class="h-4 w-4 shrink-0" />
              {{ t('nav.apiDocs') }}
            </a>
          </template>
        </nav>

        <div class="border-t border-[var(--yolk-border)] p-3 space-y-2">
          <div class="flex items-center justify-between px-2 text-xs text-[var(--yolk-fg-muted)]">
            <span class="truncate font-medium text-[var(--yolk-fg)]">{{ auth.user?.displayName }}</span>
            <span class="uppercase text-[10px] tracking-wide">{{ auth.user?.rolePreset }}</span>
          </div>
          <button
            type="button"
            class="flex w-full items-center gap-2 rounded-lg px-3 py-1.5 text-sm text-[var(--yolk-fg-muted)] hover:bg-[var(--yolk-surface)] hover:text-[var(--yolk-fg)] cursor-pointer"
            @click="handleLogout"
          >
            <LogOut class="h-4 w-4" />
            {{ t('nav.logout') }}
          </button>
        </div>
      </aside>

      <!-- Main column -->
      <div class="flex flex-1 flex-col min-w-0">
        <header
          class="sticky top-0 z-30 flex h-14 items-center justify-between gap-3 border-b border-[var(--yolk-border)] bg-[var(--yolk-surface)] px-4"
        >
          <div class="flex items-center gap-2">
            <button
              type="button"
              class="md:hidden rounded-lg p-2 text-[var(--yolk-fg-muted)] hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
              aria-label="Toggle menu"
              @click="mobileMenuOpen = !mobileMenuOpen"
            >
              <X v-if="mobileMenuOpen" class="h-5 w-5" />
              <Menu v-else class="h-5 w-5" />
            </button>
            <button
              type="button"
              class="flex items-center gap-2 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-3 py-1.5 text-sm text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-fg)] cursor-pointer"
              @click="paletteOpen = true"
            >
              <Search class="h-4 w-4" />
              <span class="hidden sm:inline">{{ t('app.commandPalette') }}</span>
              <kbd
                class="hidden sm:inline rounded border border-[var(--yolk-border)] bg-[var(--yolk-surface)] px-1.5 py-0.5 text-[11px] font-mono"
              >
                Ctrl K
              </kbd>
            </button>
          </div>

          <div class="flex items-center gap-3">
            <span
              class="inline-flex items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-medium"
              :style="
                realtime.connected
                  ? { backgroundColor: 'var(--yolk-success-bg)', color: 'var(--yolk-success-text)' }
                  : { backgroundColor: 'var(--yolk-surface-subtle)', color: 'var(--yolk-fg-muted)' }
              "
              :title="realtime.connected ? t('app.wsConnected') : t('app.wsDisconnected')"
            >
              <Wifi v-if="realtime.connected" class="h-3.5 w-3.5" />
              <WifiOff v-else class="h-3.5 w-3.5" />
              <span class="hidden sm:inline">
                {{ realtime.connected ? t('app.wsConnected') : t('app.wsDisconnected') }}
              </span>
            </span>
          </div>
        </header>

        <!-- Mobile navigation drawer -->
        <nav
          v-if="mobileMenuOpen"
          class="md:hidden border-b border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] p-3 space-y-1"
        >
          <RouterLink
            :to="{ name: 'dashboard' }"
            class="block rounded-lg px-3 py-2 text-sm font-medium"
            @click="mobileMenuOpen = false"
          >
            {{ t('nav.dashboard') }}
          </RouterLink>
          <RouterLink
            :to="{ name: 'account' }"
            class="block rounded-lg px-3 py-2 text-sm font-medium"
            @click="mobileMenuOpen = false"
          >
            {{ t('nav.account') }}
          </RouterLink>
          <template v-if="auth.isAdmin">
            <RouterLink
              :to="{ name: 'admin-users' }"
              class="block rounded-lg px-3 py-2 text-sm font-medium"
              @click="mobileMenuOpen = false"
            >
              {{ t('nav.adminUsers') }}
            </RouterLink>
            <RouterLink
              :to="{ name: 'admin-settings' }"
              class="block rounded-lg px-3 py-2 text-sm font-medium"
              @click="mobileMenuOpen = false"
            >
              {{ t('nav.adminSettings') }}
            </RouterLink>
          </template>
          <button
            type="button"
            class="w-full text-left rounded-lg px-3 py-2 text-sm text-[var(--yolk-danger-text)] cursor-pointer"
            @click="handleLogout"
          >
            {{ t('nav.logout') }}
          </button>
        </nav>

        <main class="flex-1 p-4 sm:p-6 lg:p-8 max-w-7xl w-full mx-auto">
          <RouterView />
        </main>

        <!-- Reserved persistent bottom slot for Phase 3 Audio Player -->
        <footer
          id="yolk-audio-dock"
          class="border-t border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] px-4 py-2 text-xs text-[var(--yolk-fg-muted)] flex items-center justify-between"
        >
          <span class="inline-flex items-center gap-2">
            <Headphones class="h-3.5 w-3.5" aria-hidden="true" />
            {{ t('app.audioSlotPlaceholder') }}
          </span>
          <span class="tabular-nums">Apache-2.0 · Yolk</span>
        </footer>
      </div>
    </div>

    <CommandPalette v-model:open="paletteOpen" />
  </div>
</template>
