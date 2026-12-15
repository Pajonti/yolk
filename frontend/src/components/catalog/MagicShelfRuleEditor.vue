<script setup lang="ts">
import { Plus, Trash2, FolderPlus } from 'lucide-vue-next';
import { useI18n } from 'vue-i18n';
import type { MagicShelfRuleGroup, MagicShelfRuleLeaf } from '@/api/types';

defineOptions({ name: 'MagicShelfRuleEditor' });

const props = withDefaults(
  defineProps<{
    modelValue: MagicShelfRuleGroup;
    depth?: number;
  }>(),
  { depth: 0 },
);

const emit = defineEmits<{
  'update:modelValue': [value: MagicShelfRuleGroup];
}>();

const { t } = useI18n();

const FIELD_OPTIONS = [
  { value: 'read_status', label: 'Statut de lecture' },
  { value: 'language', label: 'Langue' },
  { value: 'format', label: 'Format (EPUB, PDF, CBZ…)' },
  { value: 'media_mode', label: 'Type de média (EBOOK/AUDIOBOOK/BOTH)' },
  { value: 'author', label: 'Auteur' },
  { value: 'series', label: 'Série' },
  { value: 'series_position', label: 'Position série (next_unread/first/last)' },
  { value: 'series_gaps', label: 'Trous de série (any_gap/missing_first)' },
  { value: 'category', label: 'Catégorie' },
  { value: 'tag', label: 'Tag' },
  { value: 'mood', label: 'Humeur' },
  { value: 'published_year', label: 'Année de publication' },
  { value: 'page_count', label: 'Nombre de pages' },
  { value: 'personal_rating', label: 'Note personnelle' },
  { value: 'added_at', label: 'Date d\'ajout' },
  { value: 'metadata_presence', label: 'Métadonnée présente/manquante' },
];

const OPERATOR_OPTIONS = [
  { value: 'eq', label: '=' },
  { value: 'neq', label: '≠' },
  { value: 'in', label: 'dans (virgules)' },
  { value: 'not_in', label: 'hors de' },
  { value: 'contains', label: 'contient' },
  { value: 'gte', label: '≥' },
  { value: 'lte', label: '≤' },
  { value: 'within_last', label: 'depuis N jours' },
  { value: 'older_than', label: 'plus ancien que N jours' },
  { value: 'missing', label: 'manquant' },
];

function isGroup(item: MagicShelfRuleLeaf | MagicShelfRuleGroup): item is MagicShelfRuleGroup {
  return 'rules' in item && Array.isArray(item.rules);
}

function updateGroup(patch: Partial<MagicShelfRuleGroup>): void {
  emit('update:modelValue', { ...props.modelValue, ...patch });
}

function addLeaf(): void {
  updateGroup({
    rules: [...props.modelValue.rules, { field: 'read_status', operator: 'eq', value: 'UNREAD' }],
  });
}

function addNestedGroup(): void {
  updateGroup({
    rules: [
      ...props.modelValue.rules,
      { op: props.modelValue.op === 'AND' ? 'OR' : 'AND', rules: [{ field: 'language', operator: 'eq', value: 'fr' }] },
    ],
  });
}

function removeRule(idx: number): void {
  const next = [...props.modelValue.rules];
  next.splice(idx, 1);
  updateGroup({ rules: next });
}

function updateChild(idx: number, nextItem: MagicShelfRuleLeaf | MagicShelfRuleGroup): void {
  const next = [...props.modelValue.rules];
  next[idx] = nextItem;
  updateGroup({ rules: next });
}

function formatValue(val: MagicShelfRuleLeaf['value']): string {
  return Array.isArray(val) ? val.join(', ') : String(val ?? '');
}

function parseValue(op: string, field: string, raw: string): MagicShelfRuleLeaf['value'] {
  if (op === 'in' || op === 'not_in') {
    return raw
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
  }
  if (['published_year', 'page_count', 'personal_rating', 'age_rating'].includes(field) || op === 'within_last' || op === 'older_than') {
    const n = Number(raw);
    return Number.isFinite(n) && raw.trim() !== '' ? n : raw;
  }
  return raw;
}
</script>

<template>
  <div
    class="rounded-xl border border-[var(--yolk-border)] p-3 space-y-2.5"
    :class="depth > 0 ? 'bg-[var(--yolk-bg)]' : 'bg-[var(--yolk-surface-subtle)]'"
  >
    <div class="flex flex-wrap items-center justify-between gap-2">
      <div class="flex items-center gap-1.5">
        <span class="text-xs font-medium text-[var(--yolk-fg-muted)]">Combiner par :</span>
        <button
          type="button"
          class="rounded-md px-2.5 py-1 text-xs font-semibold cursor-pointer"
          :style="
            modelValue.op === 'AND'
              ? { backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' }
              : { backgroundColor: 'var(--yolk-surface)', color: 'var(--yolk-fg-muted)' }
          "
          @click="updateGroup({ op: 'AND' })"
        >
          ET (AND)
        </button>
        <button
          type="button"
          class="rounded-md px-2.5 py-1 text-xs font-semibold cursor-pointer"
          :style="
            modelValue.op === 'OR'
              ? { backgroundColor: 'var(--yolk-accent)', color: 'var(--yolk-accent-fg)' }
              : { backgroundColor: 'var(--yolk-surface)', color: 'var(--yolk-fg-muted)' }
          "
          @click="updateGroup({ op: 'OR' })"
        >
          OU (OR)
        </button>
      </div>

      <div class="flex items-center gap-1.5">
        <button
          type="button"
          class="inline-flex items-center gap-1 rounded-md border border-[var(--yolk-border)] bg-[var(--yolk-surface)] px-2 py-1 text-xs hover:bg-[var(--yolk-bg)] cursor-pointer"
          @click="addLeaf"
        >
          <Plus class="h-3.5 w-3.5" />
          {{ t('shelves.addRule') }}
        </button>
        <button
          v-if="depth < 3"
          type="button"
          class="inline-flex items-center gap-1 rounded-md border border-[var(--yolk-border)] bg-[var(--yolk-surface)] px-2 py-1 text-xs hover:bg-[var(--yolk-bg)] cursor-pointer"
          @click="addNestedGroup"
        >
          <FolderPlus class="h-3.5 w-3.5" />
          {{ t('shelves.addGroup') }}
        </button>
      </div>
    </div>

    <div class="space-y-2">
      <template v-for="(item, idx) in modelValue.rules" :key="idx">
        <div v-if="isGroup(item)" class="flex items-start gap-2">
          <MagicShelfRuleEditor
            class="flex-1"
            :model-value="item"
            :depth="depth + 1"
            @update:model-value="updateChild(idx, $event)"
          />
          <button
            type="button"
            class="mt-2 rounded-md p-1.5 text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-danger-text)] cursor-pointer"
            @click="removeRule(idx)"
          >
            <Trash2 class="h-4 w-4" />
          </button>
        </div>

        <div v-else class="grid gap-2 sm:grid-cols-[1fr_140px_1fr_32px] items-center">
          <select
            :value="item.field"
            class="yolk-input rounded-lg px-2.5 py-1.5 text-xs"
            @change="updateChild(idx, { ...item, field: ($event.target as HTMLSelectElement).value })"
          >
            <option v-for="f in FIELD_OPTIONS" :key="f.value" :value="f.value">{{ f.label }}</option>
          </select>

          <select
            :value="item.operator"
            class="yolk-input rounded-lg px-2.5 py-1.5 text-xs"
            @change="updateChild(idx, { ...item, operator: ($event.target as HTMLSelectElement).value })"
          >
            <option v-for="op in OPERATOR_OPTIONS" :key="op.value" :value="op.value">{{ op.label }}</option>
          </select>

          <input
            type="text"
            :value="formatValue(item.value)"
            placeholder="Valeur (ex. fr, READING, next_unread, any_gap…)"
            class="yolk-input rounded-lg px-2.5 py-1.5 text-xs"
            @input="updateChild(idx, { ...item, value: parseValue(item.operator, item.field, ($event.target as HTMLInputElement).value) })"
          />

          <button
            type="button"
            class="rounded-md p-1.5 text-[var(--yolk-fg-muted)] hover:text-[var(--yolk-danger-text)] cursor-pointer"
            @click="removeRule(idx)"
          >
            <Trash2 class="h-4 w-4" />
          </button>
        </div>
      </template>
    </div>
  </div>
</template>
