<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue';
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router';
import { useI18n } from 'vue-i18n';
import {
  LayoutDashboard,
  Library,
  Layers,
  UserPen,
  Bookmark,
  Sparkles,
  Inbox,
  NotebookPen,
  Upload,
  FolderKanban,
  UserCircle,
  Users,
  Settings,
  LogOut,
  Search,
  Menu,
  X,
  BookOpen,
  Podcast,
  ListMusic,
  Wifi,
  WifiOff,
  Loader2,
  BookMarked,
  DownloadCloud,
  CalendarDays,
  Compass,
  MessageSquarePlus,
  Sliders,
  Tablet,
  BarChart3,
  Wrench,
  Tags,
} from 'lucide-vue-next';
import { useAuthStore } from '@/stores/auth';
import { useRealtimeStore } from '@/stores/realtime';
import { useLibraryStore } from '@/stores/library';
import { useAudioPlayerStore } from '@/stores/audioPlayer';
import { useToastStore } from '@/stores/toast';
import CommandPalette from '@/components/CommandPalette.vue';
import UploadDialog from '@/components/catalog/UploadDialog.vue';

const { t } = useI18n();
const route = useRoute();
const router = useRouter();
const auth = useAuthStore();
const realtime = useRealtimeStore();
const libraryStore = useLibraryStore();
const audioPlayer = useAudioPlayerStore();
const toast = useToastStore();

const mobileMenuOpen = ref(false);
const paletteOpen = ref(false);
const uploadOpen = ref(false);

let unsubscribeWs: (() => void) | null = null;

function onKeyDown(e: KeyboardEvent): void {
  if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault();
    paletteOpen.value = !paletteOpen.value;
  }
}

onMounted(() => {
  window.addEventListener('keydown', onKeyDown);
  if (!auth.isRequesterOnly) {
    void libraryStore.refreshAll();
  }
  realtime.connect();
  unsubscribeWs = realtime.subscribe((msg) => {
    if (msg.type === 'SESSION_REVOKED') {
      toast.push(t('app.sessionRevoked'), 'warning', 6000);
      auth.clearLocalSession();
      realtime.disconnect();
      void router.push({ name: 'login' });
      return;
    }
    libraryStore.handleRealtimeEvent(msg.type, msg.payload ?? {});
    audioPlayer.handleRealtimeEvent(msg.type, msg.payload ?? {});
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

function isNavActive(name: string, paramId?: string): boolean {
  if (route.name !== name) return false;
  if (paramId !== undefined) return String(route.params.id ?? '') === paramId;
  return true;
}

function navStyle(active: boolean) {
  return active
    ? { backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }
    : undefined;
}

function navClass(active: boolean) {
  return active
    ? 'flex items-center justify-between gap-2 rounded-lg px-3 py-1.5 text-sm font-medium transition-colors'
    : 'flex items-center justify-between gap-2 rounded-lg px-3 py-1.5 text-sm font-medium text-[var(--yolk-fg-muted)] hover:bg-[var(--yolk-surface)] hover:text-[var(--yolk-fg)] transition-colors';
}
</script>

<template>
  <div class="min-h-screen flex flex-col bg-[var(--yolk-bg)] text-[var(--yolk-fg)]">
    <div class="flex flex-1 min-h-0">
      <!-- Desktop Sidebar -->
      <aside
        class="hidden md:flex md:w-64 md:flex-col shrink-0 border-r border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)]"
      >
        <div class="flex h-14 items-center gap-2.5 border-b border-[var(--yolk-border)] px-4">
          <RouterLink :to="{ name: 'dashboard' }" class="flex items-center gap-2.5 min-w-0">
            <span
              class="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg"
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
          </RouterLink>
        </div>

        <nav class="flex-1 overflow-y-auto space-y-4 p-3" aria-label="Main navigation">
          <!-- Discover (hidden for cloisonne REQUESTER) -->
          <div v-if="!auth.isRequesterOnly" class="space-y-0.5">
            <div class="px-3 pb-1 text-[11px] font-semibold uppercase tracking-wider text-[var(--yolk-fg-muted)]">
              {{ t('nav.sectionDiscover') }}
            </div>
            <RouterLink :to="{ name: 'dashboard' }" :style="navStyle(isNavActive('dashboard'))" :class="navClass(isNavActive('dashboard'))">
              <span class="flex items-center gap-2.5 truncate"><LayoutDashboard class="h-4 w-4 shrink-0" />{{ t('nav.dashboard') }}</span>
            </RouterLink>
            <RouterLink :to="{ name: 'catalog' }" :style="navStyle(isNavActive('catalog'))" :class="navClass(isNavActive('catalog'))">
              <span class="flex items-center gap-2.5 truncate"><Library class="h-4 w-4 shrink-0" />{{ t('nav.catalog') }}</span>
            </RouterLink>
            <RouterLink :to="{ name: 'series' }" :style="navStyle(isNavActive('series') || isNavActive('series-detail'))" :class="navClass(isNavActive('series') || isNavActive('series-detail'))">
              <span class="flex items-center gap-2.5 truncate"><Layers class="h-4 w-4 shrink-0" />{{ t('nav.series') }}</span>
            </RouterLink>
            <RouterLink :to="{ name: 'authors' }" :style="navStyle(isNavActive('authors') || isNavActive('author-detail'))" :class="navClass(isNavActive('authors') || isNavActive('author-detail'))">
              <span class="flex items-center gap-2.5 truncate"><UserPen class="h-4 w-4 shrink-0" />{{ t('nav.authors') }}</span>
            </RouterLink>
            <RouterLink :to="{ name: 'unshelved' }" :style="navStyle(isNavActive('unshelved'))" :class="navClass(isNavActive('unshelved'))">
              <span class="flex items-center gap-2.5 truncate"><BookMarked class="h-4 w-4 shrink-0" />{{ t('nav.unshelved') }}</span>
            </RouterLink>
          </div>

          <!-- Libraries -->
          <div v-if="!auth.isRequesterOnly && libraryStore.libraries.length" class="space-y-0.5">
            <div class="px-3 pb-1 text-[11px] font-semibold uppercase tracking-wider text-[var(--yolk-fg-muted)]">
              {{ t('nav.libraries') }}
            </div>
            <RouterLink
              v-for="lib in libraryStore.libraries"
              :key="lib.id"
              :to="{ name: 'library-catalog', params: { id: lib.id } }"
              :style="navStyle(isNavActive('library-catalog', lib.id))"
              :class="navClass(isNavActive('library-catalog', lib.id))"
            >
              <span class="truncate">{{ lib.name }}</span>
              <span class="text-[11px] font-mono opacity-75 tabular-nums">{{ lib.workCount }}</span>
            </RouterLink>
          </div>

          <!-- Collections & Tools -->
          <div v-if="!auth.isRequesterOnly" class="space-y-0.5">
            <div class="px-3 pb-1 text-[11px] font-semibold uppercase tracking-wider text-[var(--yolk-fg-muted)]">
              {{ t('nav.sectionCollections') }}
            </div>
            <RouterLink :to="{ name: 'shelves' }" :style="navStyle(isNavActive('shelves'))" :class="navClass(isNavActive('shelves'))">
              <span class="flex items-center gap-2.5 truncate"><Bookmark class="h-4 w-4 shrink-0" />{{ t('nav.shelves') }}</span>
              <span v-if="libraryStore.shelves.length" class="text-[11px] font-mono opacity-75 tabular-nums">{{ libraryStore.shelves.length }}</span>
            </RouterLink>
            <RouterLink :to="{ name: 'magic-shelves' }" :style="navStyle(isNavActive('magic-shelves'))" :class="navClass(isNavActive('magic-shelves'))">
              <span class="flex items-center gap-2.5 truncate"><Sparkles class="h-4 w-4 shrink-0" />{{ t('nav.magicShelves') }}</span>
            </RouterLink>
            <RouterLink :to="{ name: 'notebook' }" :style="navStyle(isNavActive('notebook'))" :class="navClass(isNavActive('notebook'))">
              <span class="flex items-center gap-2.5 truncate"><NotebookPen class="h-4 w-4 shrink-0" />{{ t('nav.notebook') }}</span>
            </RouterLink>
            <RouterLink :to="{ name: 'podcasts' }" :style="navStyle(isNavActive('podcasts') || isNavActive('podcast-detail'))" :class="navClass(isNavActive('podcasts') || isNavActive('podcast-detail'))">
              <span class="flex items-center gap-2.5 truncate"><Podcast class="h-4 w-4 shrink-0" />{{ t('nav.podcasts') }}</span>
            </RouterLink>
            <RouterLink :to="{ name: 'playlists' }" :style="navStyle(isNavActive('playlists'))" :class="navClass(isNavActive('playlists'))">
              <span class="flex items-center gap-2.5 truncate"><ListMusic class="h-4 w-4 shrink-0" />{{ t('nav.playlists') }}</span>
            </RouterLink>
            <RouterLink :to="{ name: 'protocols' }" :style="navStyle(isNavActive('protocols'))" :class="navClass(isNavActive('protocols'))">
              <span class="flex items-center gap-2.5 truncate"><Tablet class="h-4 w-4 shrink-0" />{{ t('nav.protocols') }}</span>
            </RouterLink>
            <RouterLink :to="{ name: 'analytics' }" :style="navStyle(isNavActive('analytics'))" :class="navClass(isNavActive('analytics'))">
              <span class="flex items-center gap-2.5 truncate"><BarChart3 class="h-4 w-4 shrink-0" />{{ t('nav.analytics') }}</span>
            </RouterLink>
            <RouterLink
              v-if="auth.hasPermission('CAN_ACCESS_DROP')"
              :to="{ name: 'drop' }"
              :style="navStyle(isNavActive('drop'))"
              :class="navClass(isNavActive('drop'))"
            >
              <span class="flex items-center gap-2.5 truncate"><Inbox class="h-4 w-4 shrink-0" />{{ t('nav.drop') }}</span>
              <span
                v-if="libraryStore.dropPendingCount > 0"
                class="rounded-full px-1.5 py-0.5 text-[10px] font-semibold tabular-nums"
                :style="{ backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' }"
              >
                {{ libraryStore.dropPendingCount }}
              </span>
            </RouterLink>
            <button
              v-if="auth.hasPermission('CAN_UPLOAD')"
              type="button"
              class="flex w-full items-center gap-2.5 rounded-lg px-3 py-1.5 text-sm font-medium text-[var(--yolk-fg-muted)] hover:bg-[var(--yolk-surface)] hover:text-[var(--yolk-fg)] transition-colors cursor-pointer"
              @click="uploadOpen = true"
            >
              <Upload class="h-4 w-4 shrink-0" />
              {{ t('nav.upload') }}
            </button>
          </div>

          <!-- Acquisition & Requests (completely hidden if acquisition.enabled & requests.enabled are both false) -->
          <div
            v-if="
              (auth.acquisitionEnabled && auth.hasPermission('CAN_MANAGE_ACQUISITION')) ||
              (auth.requestsEnabled && (auth.hasPermission('CAN_REQUEST') || auth.hasPermission('CAN_MANAGE_REQUESTS')))
            "
            class="space-y-0.5"
          >
            <div class="px-3 pb-1 text-[11px] font-semibold uppercase tracking-wider text-[var(--yolk-fg-muted)]">
              {{ t('nav.sectionAcquisition') }}
            </div>
            <template v-if="auth.acquisitionEnabled && auth.hasPermission('CAN_MANAGE_ACQUISITION') && !auth.isRequesterOnly">
              <RouterLink
                :to="{ name: 'acquisition-activity' }"
                :style="navStyle(isNavActive('acquisition-activity'))"
                :class="navClass(isNavActive('acquisition-activity'))"
              >
                <span class="flex items-center gap-2.5 truncate"><DownloadCloud class="h-4 w-4 shrink-0" />{{ t('nav.acquisitionActivity') }}</span>
              </RouterLink>
              <RouterLink
                :to="{ name: 'calendar' }"
                :style="navStyle(isNavActive('calendar'))"
                :class="navClass(isNavActive('calendar'))"
              >
                <span class="flex items-center gap-2.5 truncate"><CalendarDays class="h-4 w-4 shrink-0" />{{ t('nav.calendar') }}</span>
              </RouterLink>
              <RouterLink
                :to="{ name: 'discover' }"
                :style="navStyle(isNavActive('discover'))"
                :class="navClass(isNavActive('discover'))"
              >
                <span class="flex items-center gap-2.5 truncate"><Compass class="h-4 w-4 shrink-0" />{{ t('nav.discoverRecs') }}</span>
              </RouterLink>
            </template>
            <RouterLink
              v-if="auth.requestsEnabled && (auth.hasPermission('CAN_REQUEST') || auth.hasPermission('CAN_MANAGE_REQUESTS'))"
              :to="{ name: 'requests' }"
              :style="navStyle(isNavActive('requests'))"
              :class="navClass(isNavActive('requests'))"
            >
              <span class="flex items-center gap-2.5 truncate"><MessageSquarePlus class="h-4 w-4 shrink-0" />{{ t('nav.requests') }}</span>
            </RouterLink>
            <RouterLink
              v-if="auth.acquisitionEnabled && auth.hasPermission('CAN_MANAGE_ACQUISITION') && !auth.isRequesterOnly"
              :to="{ name: 'admin-acquisition' }"
              :style="navStyle(isNavActive('admin-acquisition'))"
              :class="navClass(isNavActive('admin-acquisition'))"
            >
              <span class="flex items-center gap-2.5 truncate"><Sliders class="h-4 w-4 shrink-0" />{{ t('nav.adminAcquisition') }}</span>
            </RouterLink>
          </div>

          <!-- Account & Admin -->
          <div class="space-y-0.5">
            <div class="px-3 pb-1 text-[11px] font-semibold uppercase tracking-wider text-[var(--yolk-fg-muted)]">
              {{ t('nav.sectionAdmin') }}
            </div>
            <RouterLink :to="{ name: 'account' }" :style="navStyle(isNavActive('account'))" :class="navClass(isNavActive('account'))">
              <span class="flex items-center gap-2.5 truncate"><UserCircle class="h-4 w-4 shrink-0" />{{ t('nav.account') }}</span>
            </RouterLink>
            <template v-if="auth.hasPermission('CAN_MANAGE_LIBRARY') || auth.isAdmin">
              <RouterLink :to="{ name: 'admin-libraries' }" :style="navStyle(isNavActive('admin-libraries'))" :class="navClass(isNavActive('admin-libraries'))">
                <span class="flex items-center gap-2.5 truncate"><FolderKanban class="h-4 w-4 shrink-0" />{{ t('nav.adminLibraries') }}</span>
              </RouterLink>
              <RouterLink :to="{ name: 'admin-pipelines' }" :style="navStyle(isNavActive('admin-pipelines'))" :class="navClass(isNavActive('admin-pipelines'))">
                <span class="flex items-center gap-2.5 truncate"><Wrench class="h-4 w-4 shrink-0" />{{ t('nav.adminPipelines') }}</span>
              </RouterLink>
              <RouterLink :to="{ name: 'admin-metadata-manager' }" :style="navStyle(isNavActive('admin-metadata-manager'))" :class="navClass(isNavActive('admin-metadata-manager'))">
                <span class="flex items-center gap-2.5 truncate"><Tags class="h-4 w-4 shrink-0" />{{ t('nav.adminMetadataManager') }}</span>
              </RouterLink>
            </template>
            <template v-if="auth.isAdmin">
              <RouterLink :to="{ name: 'admin-users' }" :style="navStyle(isNavActive('admin-users'))" :class="navClass(isNavActive('admin-users'))">
                <span class="flex items-center gap-2.5 truncate"><Users class="h-4 w-4 shrink-0" />{{ t('nav.adminUsers') }}</span>
              </RouterLink>
              <RouterLink :to="{ name: 'admin-settings' }" :style="navStyle(isNavActive('admin-settings'))" :class="navClass(isNavActive('admin-settings'))">
                <span class="flex items-center gap-2.5 truncate"><Settings class="h-4 w-4 shrink-0" />{{ t('nav.adminSettings') }}</span>
              </RouterLink>
              <a
                href="/api/docs"
                target="_blank"
                rel="noopener"
                class="flex items-center gap-2.5 rounded-lg px-3 py-1.5 text-sm font-medium text-[var(--yolk-fg-muted)] hover:bg-[var(--yolk-surface)] hover:text-[var(--yolk-fg)] transition-colors"
              >
                <BookOpen class="h-4 w-4 shrink-0" />
                {{ t('nav.apiDocs') }}
              </a>
            </template>
          </div>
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

          <div class="flex items-center gap-2.5">
            <span
              v-if="libraryStore.activeScan"
              class="inline-flex items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-medium tabular-nums"
              :style="{ backgroundColor: 'var(--yolk-accent-tint)', color: 'var(--yolk-accent-text)' }"
            >
              <Loader2 class="h-3.5 w-3.5 animate-spin" />
              Scan {{ libraryStore.activeScan.scanned }}/{{ libraryStore.activeScan.total }}
            </span>

            <button
              v-if="auth.hasPermission('CAN_UPLOAD')"
              type="button"
              class="hidden sm:inline-flex items-center gap-1.5 rounded-lg border border-[var(--yolk-border)] bg-[var(--yolk-bg)] px-2.5 py-1 text-xs font-medium hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
              @click="uploadOpen = true"
            >
              <Upload class="h-3.5 w-3.5" />
              {{ t('common.upload') }}
            </button>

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
              <span class="hidden lg:inline">
                {{ realtime.connected ? t('app.wsConnected') : t('app.wsDisconnected') }}
              </span>
            </span>
          </div>
        </header>

        <!-- Mobile navigation drawer -->
        <nav
          v-if="mobileMenuOpen"
          class="md:hidden border-b border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] p-3 grid grid-cols-2 gap-1 text-sm"
        >
          <RouterLink :to="{ name: 'dashboard' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.dashboard') }}</RouterLink>
          <RouterLink :to="{ name: 'catalog' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.catalog') }}</RouterLink>
          <RouterLink :to="{ name: 'series' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.series') }}</RouterLink>
          <RouterLink :to="{ name: 'authors' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.authors') }}</RouterLink>
          <RouterLink :to="{ name: 'shelves' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.shelves') }}</RouterLink>
          <RouterLink :to="{ name: 'magic-shelves' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.magicShelves') }}</RouterLink>
          <RouterLink :to="{ name: 'notebook' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.notebook') }}</RouterLink>
          <RouterLink :to="{ name: 'podcasts' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.podcasts') }}</RouterLink>
          <RouterLink :to="{ name: 'playlists' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.playlists') }}</RouterLink>
          <RouterLink :to="{ name: 'analytics' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.analytics') }}</RouterLink>
          <RouterLink v-if="auth.hasPermission('CAN_ACCESS_DROP')" :to="{ name: 'drop' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.drop') }}</RouterLink>
          <RouterLink v-if="auth.isAdmin" :to="{ name: 'admin-libraries' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.adminLibraries') }}</RouterLink>
          <RouterLink v-if="auth.isAdmin" :to="{ name: 'admin-pipelines' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.adminPipelines') }}</RouterLink>
          <RouterLink v-if="auth.isAdmin" :to="{ name: 'admin-metadata-manager' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.adminMetadataManager') }}</RouterLink>
          <RouterLink :to="{ name: 'account' }" class="rounded-lg px-3 py-2 font-medium" @click="mobileMenuOpen = false">{{ t('nav.account') }}</RouterLink>
        </nav>

        <main class="flex-1 p-4 sm:p-6 max-w-7xl w-full mx-auto" :class="audioPlayer.isVisible ? 'pb-28' : ''">
          <RouterView />
        </main>
      </div>
    </div>

    <CommandPalette v-model:open="paletteOpen" />
    <UploadDialog v-model:open="uploadOpen" />
  </div>
</template>
