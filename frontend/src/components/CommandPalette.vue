<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import { useI18n } from 'vue-i18n';
import { Search, LayoutDashboard, UserCircle, Users, Settings, BookOpen, Moon, Sun } from 'lucide-vue-next';
import YDialog from '@/components/ui/YDialog.vue';
import { useAuthStore } from '@/stores/auth';
import { useThemeStore } from '@/stores/theme';

const open = defineModel<boolean>('open', { default: false });

const router = useRouter();
const { t } = useI18n();
const auth = useAuthStore();
const theme = useThemeStore();

const query = ref('');

interface CommandAction {
  id: string;
  label: string;
  hint: string;
  icon: unknown;
  run: () => void;
}

const actions = computed<CommandAction[]>(() => {
  const list: CommandAction[] = [
    {
      id: 'dashboard',
      label: t('nav.dashboard'),
      hint: '/',
      icon: LayoutDashboard,
      run: () => void router.push({ name: 'dashboard' }),
    },
    {
      id: 'account',
      label: t('nav.account'),
      hint: '/account',
      icon: UserCircle,
      run: () => void router.push({ name: 'account' }),
    },
    {
      id: 'toggle-theme',
      label: theme.resolvedSurface === 'light' ? `${t('theme.mode')}: ${t('theme.dark')}` : `${t('theme.mode')}: ${t('theme.light')}`,
      hint: 'theme',
      icon: theme.resolvedSurface === 'light' ? Moon : Sun,
      run: () => theme.setTheme(theme.resolvedSurface === 'light' ? 'dark' : 'light'),
    },
  ];

  if (auth.isAdmin) {
    list.push(
      {
        id: 'admin-users',
        label: t('nav.adminUsers'),
        hint: '/admin/users',
        icon: Users,
        run: () => void router.push({ name: 'admin-users' }),
      },
      {
        id: 'admin-settings',
        label: t('nav.adminSettings'),
        hint: '/admin/settings',
        icon: Settings,
        run: () => void router.push({ name: 'admin-settings' }),
      },
      {
        id: 'api-docs',
        label: t('nav.apiDocs'),
        hint: '/api/docs',
        icon: BookOpen,
        run: () => window.open('/api/docs', '_blank', 'noopener'),
      },
    );
  }
  return list;
});

const filtered = computed(() => {
  const needle = query.value.trim().toLowerCase();
  if (!needle) return actions.value;
  return actions.value.filter(
    (a) => a.label.toLowerCase().includes(needle) || a.hint.toLowerCase().includes(needle),
  );
});

watch(open, (val) => {
  if (val) query.value = '';
});

function execute(action: CommandAction): void {
  open.value = false;
  action.run();
}
</script>

<template>
  <YDialog v-model:open="open" :title="t('app.commandPalette')" max-width-class="max-w-md">
    <div class="relative">
      <Search class="pointer-events-none absolute left-3 top-2.5 h-4 w-4 text-[var(--yolk-fg-muted)]" />
      <input
        v-model="query"
        type="search"
        autofocus
        :placeholder="t('app.commandHint')"
        class="yolk-input w-full rounded-lg py-2 pl-9 pr-3 text-sm"
      />
    </div>
    <ul class="mt-3 max-h-64 overflow-y-auto divide-y divide-[var(--yolk-border)]">
      <li v-for="action in filtered" :key="action.id">
        <button
          type="button"
          class="flex w-full items-center justify-between gap-3 px-2.5 py-2.5 text-left text-sm rounded-md hover:bg-[var(--yolk-surface-subtle)] cursor-pointer"
          @click="execute(action)"
        >
          <span class="flex items-center gap-2.5 text-[var(--yolk-fg)]">
            <component :is="action.icon" class="h-4 w-4 text-[var(--yolk-accent-text)]" />
            {{ action.label }}
          </span>
          <span class="text-xs font-mono text-[var(--yolk-fg-muted)]">{{ action.hint }}</span>
        </button>
      </li>
      <li v-if="filtered.length === 0" class="py-6 text-center text-sm text-[var(--yolk-fg-muted)]">
        {{ t('app.noResults') }}
      </li>
    </ul>
  </YDialog>
</template>
