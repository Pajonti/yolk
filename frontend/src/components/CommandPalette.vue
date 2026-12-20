<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import { useI18n } from 'vue-i18n';
import {
  Search,
  LayoutDashboard,
  Library,
  Layers,
  UserPen,
  Bookmark,
  Sparkles,
  Inbox,
  NotebookPen,
  FolderKanban,
  UserCircle,
  Users,
  Settings,
  BookOpen,
  Moon,
  Sun,
  BarChart3,
  Wrench,
  Tags,
} from 'lucide-vue-next';
import YDialog from '@/components/ui/YDialog.vue';
import { useAuthStore } from '@/stores/auth';
import { useThemeStore } from '@/stores/theme';
import { apiRequest } from '@/api/client';
import type { ContributorSummaryView, SeriesSummaryView, WorkCardView } from '@/api/types';

const open = defineModel<boolean>('open', { default: false });

const router = useRouter();
const { t } = useI18n();
const auth = useAuthStore();
const theme = useThemeStore();

const query = ref('');
const searching = ref(false);
const searchResults = ref<{
  works: WorkCardView[];
  series: SeriesSummaryView[];
  contributors: ContributorSummaryView[];
  shelves: Array<{ id: string; name: string }>;
}>({ works: [], series: [], contributors: [], shelves: [] });

let debounceTimer: ReturnType<typeof setTimeout> | null = null;

interface CommandAction {
  id: string;
  label: string;
  hint: string;
  icon: unknown;
  run: () => void;
}

const actions = computed<CommandAction[]>(() => {
  const list: CommandAction[] = [
    { id: 'dashboard', label: t('nav.dashboard'), hint: '/', icon: LayoutDashboard, run: () => void router.push({ name: 'dashboard' }) },
    { id: 'catalog', label: t('nav.catalog'), hint: '/catalog', icon: Library, run: () => void router.push({ name: 'catalog' }) },
    { id: 'series', label: t('nav.series'), hint: '/series', icon: Layers, run: () => void router.push({ name: 'series' }) },
    { id: 'authors', label: t('nav.authors'), hint: '/authors', icon: UserPen, run: () => void router.push({ name: 'authors' }) },
    { id: 'shelves', label: t('nav.shelves'), hint: '/shelves', icon: Bookmark, run: () => void router.push({ name: 'shelves' }) },
    { id: 'magic-shelves', label: t('nav.magicShelves'), hint: '/magic-shelves', icon: Sparkles, run: () => void router.push({ name: 'magic-shelves' }) },
    { id: 'notebook', label: t('nav.notebook'), hint: '/notebook', icon: NotebookPen, run: () => void router.push({ name: 'notebook' }) },
    { id: 'analytics', label: t('nav.analytics'), hint: '/analytics', icon: BarChart3, run: () => void router.push({ name: 'analytics' }) },
    { id: 'account', label: t('nav.account'), hint: '/account', icon: UserCircle, run: () => void router.push({ name: 'account' }) },
    {
      id: 'toggle-theme',
      label: theme.resolvedSurface === 'light' ? `${t('theme.mode')}: ${t('theme.dark')}` : `${t('theme.mode')}: ${t('theme.light')}`,
      hint: 'theme',
      icon: theme.resolvedSurface === 'light' ? Moon : Sun,
      run: () => theme.setTheme(theme.resolvedSurface === 'light' ? 'dark' : 'light'),
    },
  ];
  if (auth.hasPermission('CAN_ACCESS_DROP')) {
    list.push({ id: 'drop', label: t('nav.drop'), hint: '/drop', icon: Inbox, run: () => void router.push({ name: 'drop' }) });
  }
  if (auth.isAdmin) {
    list.push(
      { id: 'admin-libraries', label: t('nav.adminLibraries'), hint: '/admin/libraries', icon: FolderKanban, run: () => void router.push({ name: 'admin-libraries' }) },
      { id: 'admin-pipelines', label: t('nav.adminPipelines'), hint: '/admin/pipelines', icon: Wrench, run: () => void router.push({ name: 'admin-pipelines' }) },
      { id: 'admin-metadata-manager', label: t('nav.adminMetadataManager'), hint: '/admin/metadata-manager', icon: Tags, run: () => void router.push({ name: 'admin-metadata-manager' }) },
      { id: 'admin-users', label: t('nav.adminUsers'), hint: '/admin/users', icon: Users, run: () => void router.push({ name: 'admin-users' }) },
      { id: 'admin-settings', label: t('nav.adminSettings'), hint: '/admin/settings', icon: Settings, run: () => void router.push({ name: 'admin-settings' }) },
      { id: 'api-docs', label: t('nav.apiDocs'), hint: '/api/docs', icon: BookOpen, run: () => window.open('/api/docs', '_blank', 'noopener') },
    );
  }
  return list;
});

const filteredActions = computed(() => {
  const needle = query.value.trim().toLowerCase();
  if (!needle) return actions.value;
  return actions.value.filter((a) => a.label.toLowerCase().includes(needle) || a.hint.toLowerCase().includes(needle));
});

watch(open, (val) => {
  if (val) {
    query.value = '';
    searchResults.value = { works: [], series: [], contributors: [], shelves: [] };
  }
});

watch(query, (val) => {
  if (debounceTimer) clearTimeout(debounceTimer);
  const trimmed = val.trim();
  if (trimmed.length < 2) {
    searchResults.value = { works: [], series: [], contributors: [], shelves: [] };
    searching.value = false;
    return;
  }
  searching.value = true;
  debounceTimer = setTimeout(async () => {
    try {
      const res = await apiRequest<typeof searchResults.value>(`/api/v1/search?q=${encodeURIComponent(trimmed)}`);
      searchResults.value = res;
    } catch {
      searchResults.value = { works: [], series: [], contributors: [], shelves: [] };
    } finally {
      searching.value = false;
    }
  }, 180);
});

function go(routeObj: Parameters<typeof router.push>[0]): void {
  open.value = false;
  void router.push(routeObj);
}

function execute(action: CommandAction): void {
  open.value = false;
  action.run();
}
</script>

<template>
  <YDialog v-model:open="open" :title="t('app.commandPalette')" max-width-class="max-w-lg">
    <div class="relative">
      <Search class="pointer-events-none absolute left-3 top-2.5 h-4 w-4 text-[var(--yolk-fg-muted)]" />
      <input
        v-model="query"
        type="search"
        autofocus
        :placeholder="t('catalog.searchPlaceholder')"
        class="yolk-input w-full rounded-lg py-2 pl-9 pr-3 text-sm"
      />
    </div>

    <div class="mt-3 max-h-96 overflow-y-auto space-y-3">
      <!-- FTS5 Works results -->
      <div v-if="searchResults.works.length">
        <div class="px-2 pb-1 text-[11px] font-semibold uppercase tracking-wider text-[var(--yolk-fg-muted)]">
          Œuvres
        </div>
        <ul class="divide-y divide-[var(--yolk-border)]">
          <li v-for="w in searchResults.works" :key="w.id">
            <button
              type="button"
              class="flex w-full items-center justify-between gap-3 rounded-md px-2.5 py-2 text-left text-sm hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
              @click="go({ name: 'work-detail', params: { id: w.id } })"
            >
              <div class="min-w-0">
                <div class="truncate font-medium">{{ w.title }}</div>
                <div class="truncate text-xs text-[var(--yolk-fg-muted)]">
                  {{ w.authors.join(', ') || '—' }}
                  <template v-if="w.seriesName"> · {{ w.seriesName }}</template>
                </div>
              </div>
              <span v-if="w.primaryFormat" class="font-mono text-[11px] text-[var(--yolk-fg-muted)] shrink-0">
                {{ w.primaryFormat }}
              </span>
            </button>
          </li>
        </ul>
      </div>

      <!-- Series & Authors -->
      <div v-if="searchResults.series.length">
        <div class="px-2 pb-1 text-[11px] font-semibold uppercase tracking-wider text-[var(--yolk-fg-muted)]">
          {{ t('nav.series') }}
        </div>
        <div class="flex flex-wrap gap-1.5 px-1">
          <button
            v-for="s in searchResults.series"
            :key="s.id"
            type="button"
            class="rounded-md border border-[var(--yolk-border)] px-2.5 py-1 text-xs hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
            @click="go({ name: 'series-detail', params: { id: s.id } })"
          >
            {{ s.title }}
          </button>
        </div>
      </div>

      <div v-if="searchResults.contributors.length">
        <div class="px-2 pb-1 text-[11px] font-semibold uppercase tracking-wider text-[var(--yolk-fg-muted)]">
          {{ t('nav.authors') }}
        </div>
        <div class="flex flex-wrap gap-1.5 px-1">
          <button
            v-for="c in searchResults.contributors"
            :key="c.id"
            type="button"
            class="rounded-md border border-[var(--yolk-border)] px-2.5 py-1 text-xs hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
            @click="go({ name: 'author-detail', params: { id: c.id } })"
          >
            {{ c.name }}
          </button>
        </div>
      </div>

      <!-- Navigation actions -->
      <div v-if="filteredActions.length">
        <div class="px-2 pb-1 text-[11px] font-semibold uppercase tracking-wider text-[var(--yolk-fg-muted)]">
          Navigation
        </div>
        <ul class="divide-y divide-[var(--yolk-border)]">
          <li v-for="action in filteredActions" :key="action.id">
            <button
              type="button"
              class="flex w-full items-center justify-between gap-3 px-2.5 py-2 text-left text-sm rounded-md hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
              @click="execute(action)"
            >
              <span class="flex items-center gap-2.5 text-[var(--yolk-fg)]">
                <component :is="action.icon" class="h-4 w-4 text-[var(--yolk-accent-text)]" />
                {{ action.label }}
              </span>
              <span class="text-xs font-mono text-[var(--yolk-fg-muted)]">{{ action.hint }}</span>
            </button>
          </li>
        </ul>
      </div>

      <div
        v-if="!searching && filteredActions.length === 0 && searchResults.works.length === 0 && searchResults.series.length === 0"
        class="py-6 text-center text-sm text-[var(--yolk-fg-muted)]"
      >
        {{ t('app.noResults') }}
      </div>
    </div>
  </YDialog>
</template>
