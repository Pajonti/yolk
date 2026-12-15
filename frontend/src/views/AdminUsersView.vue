<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { UserPlus, Shield, Filter, Trash2, Plus } from 'lucide-vue-next';
import YButton from '@/components/ui/YButton.vue';
import YBadge from '@/components/ui/YBadge.vue';
import YDialog from '@/components/ui/YDialog.vue';
import { apiRequest, ApiError } from '@/api/client';
import { useToastStore } from '@/stores/toast';
import {
  ALL_PERMISSIONS,
  type DeleteImpact,
  type Permission,
  type RestrictionMode,
  type RestrictionRule,
  type RestrictionType,
  type RolePreset,
  type UserSummary,
} from '@/api/types';

const { t } = useI18n();
const toast = useToastStore();

const users = ref<UserSummary[]>([]);
const loading = ref(false);

const createOpen = ref(false);
const creating = ref(false);
const newUser = reactive({
  username: '',
  displayName: '',
  email: '',
  password: '',
  rolePreset: 'USER' as RolePreset,
});

const selectedUser = ref<UserSummary | null>(null);
const permDialogOpen = ref(false);
const editingPermissions = ref<Set<Permission>>(new Set());
const savingPerms = ref(false);

const restrictDialogOpen = ref(false);
const editingRestrictions = ref<RestrictionRule[]>([]);
const savingRestrictions = ref(false);

const deleteDialogOpen = ref(false);
const deleteImpact = ref<DeleteImpact | null>(null);
const deleteStrategy = ref<'purge' | 'reassign'>('purge');
const reassignTo = ref('');
const deleting = ref(false);

const rolePresets: RolePreset[] = ['ADMIN', 'USER', 'REQUESTER', 'GUEST'];
const restrictionTypes: RestrictionType[] = ['LIBRARY', 'CATEGORY', 'TAG', 'MOOD', 'EXPLICIT', 'AGE_RATING', 'CUSTOM_FIELD'];
const restrictionModes: RestrictionMode[] = ['EXCLUDE', 'ALLOW_ONLY'];

async function loadUsers(): Promise<void> {
  loading.value = true;
  try {
    users.value = await apiRequest<UserSummary[]>('/api/v1/users');
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  } finally {
    loading.value = false;
  }
}

onMounted(() => void loadUsers());

async function createUser(): Promise<void> {
  creating.value = true;
  try {
    await apiRequest('/api/v1/users', {
      method: 'POST',
      body: {
        username: newUser.username.trim(),
        displayName: newUser.displayName.trim(),
        email: newUser.email.trim(),
        password: newUser.password,
        rolePreset: newUser.rolePreset,
      },
    });
    createOpen.value = false;
    newUser.username = '';
    newUser.displayName = '';
    newUser.email = '';
    newUser.password = '';
    newUser.rolePreset = 'USER';
    await loadUsers();
    toast.push(t('common.saved'), 'success');
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  } finally {
    creating.value = false;
  }
}

function openPermissions(user: UserSummary): void {
  selectedUser.value = user;
  editingPermissions.value = new Set(user.permissions);
  permDialogOpen.value = true;
}

function togglePermission(perm: Permission): void {
  const next = new Set(editingPermissions.value);
  if (next.has(perm)) {
    next.delete(perm);
  } else {
    next.add(perm);
  }
  editingPermissions.value = next;
}

async function savePermissions(): Promise<void> {
  if (!selectedUser.value) return;
  savingPerms.value = true;
  try {
    await apiRequest(`/api/v1/users/${selectedUser.value.id}/permissions`, {
      method: 'PUT',
      body: { permissions: Array.from(editingPermissions.value) },
    });
    permDialogOpen.value = false;
    await loadUsers();
    toast.push(t('common.saved'), 'success');
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  } finally {
    savingPerms.value = false;
  }
}

async function openRestrictions(user: UserSummary): Promise<void> {
  selectedUser.value = user;
  try {
    editingRestrictions.value = await apiRequest<RestrictionRule[]>(`/api/v1/users/${user.id}/restrictions`);
    restrictDialogOpen.value = true;
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  }
}

function addRestrictionRow(): void {
  editingRestrictions.value = [
    ...editingRestrictions.value,
    { type: 'TAG', mode: 'EXCLUDE', targetValue: '' },
  ];
}

function removeRestrictionRow(idx: number): void {
  editingRestrictions.value = editingRestrictions.value.filter((_, i) => i !== idx);
}

async function saveRestrictions(): Promise<void> {
  if (!selectedUser.value) return;
  savingRestrictions.value = true;
  try {
    const cleaned = editingRestrictions.value.filter((r) => r.targetValue.trim().length > 0);
    await apiRequest(`/api/v1/users/${selectedUser.value.id}/restrictions`, {
      method: 'PUT',
      body: cleaned,
    });
    restrictDialogOpen.value = false;
    toast.push(t('common.saved'), 'success');
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  } finally {
    savingRestrictions.value = false;
  }
}

async function openDelete(user: UserSummary): Promise<void> {
  selectedUser.value = user;
  deleteStrategy.value = 'purge';
  reassignTo.value = users.value.find((u) => u.id !== user.id)?.id ?? '';
  try {
    deleteImpact.value = await apiRequest<DeleteImpact>(`/api/v1/users/${user.id}/delete-impact`);
    deleteDialogOpen.value = true;
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  }
}

async function confirmDelete(): Promise<void> {
  if (!selectedUser.value) return;
  deleting.value = true;
  try {
    const params = new URLSearchParams({ strategy: deleteStrategy.value });
    if (deleteStrategy.value === 'reassign' && reassignTo.value) {
      params.set('reassignTo', reassignTo.value);
    }
    await apiRequest(`/api/v1/users/${selectedUser.value.id}?${params.toString()}`, {
      method: 'DELETE',
    });
    deleteDialogOpen.value = false;
    await loadUsers();
    toast.push(t('common.saved'), 'success');
  } catch (err) {
    toast.push(err instanceof ApiError ? err.detail : String(err), 'danger');
  } finally {
    deleting.value = false;
  }
}
</script>

<template>
  <div class="space-y-6">
    <div class="flex flex-wrap items-center justify-between gap-4">
      <h1 class="text-2xl font-semibold tracking-tight">{{ t('users.title') }}</h1>
      <YButton @click="createOpen = true">
        <UserPlus class="h-4 w-4" />
        {{ t('users.newUser') }}
      </YButton>
    </div>

    <div class="rounded-xl yolk-surface overflow-x-auto">
      <table class="w-full text-left text-sm">
        <thead class="border-b border-[var(--yolk-border)] bg-[var(--yolk-surface-subtle)] text-xs uppercase text-[var(--yolk-fg-muted)]">
          <tr>
            <th class="px-4 py-3 font-medium">User</th>
            <th class="px-4 py-3 font-medium">{{ t('users.role') }}</th>
            <th class="px-4 py-3 font-medium">{{ t('users.status') }}</th>
            <th class="px-4 py-3 font-medium">{{ t('users.provisioning') }}</th>
            <th class="px-4 py-3 font-medium text-right">Actions</th>
          </tr>
        </thead>
        <tbody class="divide-y divide-[var(--yolk-border)]">
          <tr v-if="loading">
            <td colspan="5" class="px-4 py-6 text-center text-[var(--yolk-fg-muted)]">{{ t('common.loading') }}</td>
          </tr>
          <tr v-for="u in users" :key="u.id" class="hover:bg-[var(--yolk-surface-subtle)]/60">
            <td class="px-4 py-3">
              <div class="font-medium text-[var(--yolk-fg)]">{{ u.displayName }}</div>
              <div class="text-xs text-[var(--yolk-fg-muted)]">@{{ u.username }} {{ u.email ? `· ${u.email}` : '' }}</div>
            </td>
            <td class="px-4 py-3">
              <YBadge :tone="u.rolePreset === 'ROOT' || u.rolePreset === 'ADMIN' ? 'accent' : 'neutral'">
                {{ u.rolePreset }}
              </YBadge>
            </td>
            <td class="px-4 py-3">
              <YBadge v-if="u.locked" tone="danger">{{ t('users.locked') }}</YBadge>
              <YBadge v-else :tone="u.active ? 'success' : 'neutral'">
                {{ u.active ? t('common.active') : t('common.inactive') }}
              </YBadge>
            </td>
            <td class="px-4 py-3 text-xs font-mono text-[var(--yolk-fg-muted)]">{{ u.provisioningMethod }}</td>
            <td class="px-4 py-3">
              <div class="flex items-center justify-end gap-1">
                <YButton variant="ghost" size="sm" @click="openPermissions(u)">
                  <Shield class="h-3.5 w-3.5" />
                  <span class="hidden sm:inline">{{ u.permissions.length }}</span>
                </YButton>
                <YButton variant="ghost" size="sm" @click="openRestrictions(u)">
                  <Filter class="h-3.5 w-3.5" />
                </YButton>
                <YButton
                  v-if="u.rolePreset !== 'ROOT'"
                  variant="ghost"
                  size="sm"
                  @click="openDelete(u)"
                >
                  <Trash2 class="h-3.5 w-3.5 text-[var(--yolk-danger-text)]" />
                </YButton>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <!-- Create user modal -->
    <YDialog v-model:open="createOpen" :title="t('users.newUser')">
      <form class="space-y-3" @submit.prevent="createUser">
        <div>
          <label class="block text-sm font-medium mb-1">{{ t('setup.username') }}</label>
          <input v-model="newUser.username" required minlength="2" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </div>
        <div>
          <label class="block text-sm font-medium mb-1">{{ t('setup.displayName') }}</label>
          <input v-model="newUser.displayName" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </div>
        <div>
          <label class="block text-sm font-medium mb-1">{{ t('setup.email') }}</label>
          <input v-model="newUser.email" type="email" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </div>
        <div>
          <label class="block text-sm font-medium mb-1">{{ t('setup.password') }}</label>
          <input v-model="newUser.password" type="password" required minlength="8" class="yolk-input w-full rounded-lg px-3 py-2 text-sm" />
        </div>
        <div>
          <label class="block text-sm font-medium mb-1">{{ t('users.role') }}</label>
          <select v-model="newUser.rolePreset" class="yolk-input w-full rounded-lg px-3 py-2 text-sm">
            <option v-for="r in rolePresets" :key="r" :value="r">{{ r }}</option>
          </select>
        </div>
        <div class="flex justify-end gap-2 pt-2">
          <YButton variant="secondary" @click="createOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton type="submit" :loading="creating">{{ t('common.create') }}</YButton>
        </div>
      </form>
    </YDialog>

    <!-- Permissions matrix modal -->
    <YDialog
      v-model:open="permDialogOpen"
      :title="`${t('users.permissions')} — ${selectedUser?.username ?? ''}`"
      max-width-class="max-w-2xl"
    >
      <div class="grid gap-2 sm:grid-cols-2 max-h-80 overflow-y-auto pr-1">
        <label
          v-for="perm in ALL_PERMISSIONS"
          :key="perm"
          class="flex items-center gap-2.5 rounded-lg border border-[var(--yolk-border)] px-3 py-2 text-xs font-mono cursor-pointer hover:bg-[var(--yolk-surface-subtle)]"
        >
          <input
            type="checkbox"
            :checked="editingPermissions.has(perm)"
            @change="togglePermission(perm)"
          />
          <span class="truncate">{{ perm }}</span>
        </label>
      </div>
      <div class="flex justify-end gap-2 pt-4">
        <YButton variant="secondary" @click="permDialogOpen = false">{{ t('common.cancel') }}</YButton>
        <YButton :loading="savingPerms" @click="savePermissions">{{ t('users.savePermissions') }}</YButton>
      </div>
    </YDialog>

    <!-- Content restrictions modal -->
    <YDialog
      v-model:open="restrictDialogOpen"
      :title="`${t('users.restrictions')} — ${selectedUser?.username ?? ''}`"
      max-width-class="max-w-xl"
    >
      <div class="space-y-3">
        <div v-for="(rule, idx) in editingRestrictions" :key="idx" class="flex flex-wrap sm:flex-nowrap items-center gap-2">
          <select v-model="rule.type" class="yolk-input rounded-lg px-2 py-1.5 text-xs">
            <option v-for="rt in restrictionTypes" :key="rt" :value="rt">{{ rt }}</option>
          </select>
          <select v-model="rule.mode" class="yolk-input rounded-lg px-2 py-1.5 text-xs">
            <option v-for="rm in restrictionModes" :key="rm" :value="rm">{{ rm }}</option>
          </select>
          <input v-model="rule.targetValue" placeholder="value…" class="yolk-input flex-1 rounded-lg px-2.5 py-1.5 text-xs" />
          <YButton variant="ghost" size="sm" @click="removeRestrictionRow(idx)">
            <Trash2 class="h-3.5 w-3.5" />
          </YButton>
        </div>

        <YButton variant="secondary" size="sm" @click="addRestrictionRow">
          <Plus class="h-3.5 w-3.5" />
          {{ t('users.addRestriction') }}
        </YButton>

        <div class="flex justify-end gap-2 pt-3">
          <YButton variant="secondary" @click="restrictDialogOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton :loading="savingRestrictions" @click="saveRestrictions">{{ t('users.saveRestrictions') }}</YButton>
        </div>
      </div>
    </YDialog>

    <!-- Delete impact modal -->
    <YDialog
      v-model:open="deleteDialogOpen"
      :title="t('users.deleteTitle', { username: selectedUser?.username ?? '' })"
    >
      <div v-if="deleteImpact" class="space-y-4 text-sm">
        <p class="text-[var(--yolk-fg-muted)]">
          {{
            t('users.deleteImpact', {
              sessions: deleteImpact.activeSessions,
              keys: deleteImpact.apiKeys,
              restrictions: deleteImpact.restrictions,
            })
          }}
        </p>

        <div class="space-y-2">
          <label class="flex items-center gap-2 cursor-pointer">
            <input v-model="deleteStrategy" type="radio" value="purge" />
            <span>{{ t('users.strategyPurge') }}</span>
          </label>
          <label class="flex items-center gap-2 cursor-pointer">
            <input v-model="deleteStrategy" type="radio" value="reassign" />
            <span>{{ t('users.strategyReassign') }}</span>
          </label>
        </div>

        <div v-if="deleteStrategy === 'reassign'">
          <label class="block text-xs font-medium mb-1">{{ t('users.reassignTarget') }}</label>
          <select v-model="reassignTo" class="yolk-input w-full rounded-lg px-3 py-2 text-sm">
            <option
              v-for="candidate in users.filter((u) => u.id !== selectedUser?.id)"
              :key="candidate.id"
              :value="candidate.id"
            >
              {{ candidate.displayName }} (@{{ candidate.username }})
            </option>
          </select>
        </div>

        <div class="flex justify-end gap-2 pt-2">
          <YButton variant="secondary" @click="deleteDialogOpen = false">{{ t('common.cancel') }}</YButton>
          <YButton variant="danger" :loading="deleting" @click="confirmDelete">{{ t('common.delete') }}</YButton>
        </div>
      </div>
    </YDialog>
  </div>
</template>
