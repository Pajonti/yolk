import { describe, it, expect, beforeEach, vi } from 'vitest';
import { mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createI18n } from 'vue-i18n';
import fr from '@/i18n/locales/fr.json';
import MagicShelfRuleEditor from '@/components/catalog/MagicShelfRuleEditor.vue';
import { useLibraryStore } from '@/stores/library';
import type { MagicShelfRuleGroup } from '@/api/types';

const i18n = createI18n({
  legacy: false,
  locale: 'fr',
  messages: { fr },
});

describe('Phase 1 frontend catalog, Magic Shelf AST & library store', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
  });

  it('MagicShelfRuleEditor emits updated recursive AND/OR AST when adding rules and groups', async () => {
    const initial: MagicShelfRuleGroup = {
      op: 'AND',
      rules: [{ field: 'read_status', operator: 'eq', value: 'UNREAD' }],
    };

    const wrapper = mount(MagicShelfRuleEditor, {
      props: { modelValue: initial },
      global: { plugins: [i18n] },
    });

    // Click OR button
    const orBtn = wrapper.findAll('button').find((b) => b.text().includes('OU (OR)'));
    expect(orBtn).toBeDefined();
    await orBtn!.trigger('click');
    const emittedOr = wrapper.emitted('update:modelValue')?.[0]?.[0] as MagicShelfRuleGroup;
    expect(emittedOr.op).toBe('OR');

    // Click Add nested group
    const groupBtn = wrapper.findAll('button').find((b) => b.text().includes('Ajouter un sous-groupe'));
    expect(groupBtn).toBeDefined();
    await groupBtn!.trigger('click');
    const emittedGroup = wrapper.emitted('update:modelValue')?.[1]?.[0] as MagicShelfRuleGroup;
    expect(emittedGroup.rules).toHaveLength(2);
    expect('rules' in emittedGroup.rules[1]!).toBe(true);
  });

  it('libraryStore tracks WS drop count, scan progress and maps formats to web readers', () => {
    const store = useLibraryStore();
    store.handleRealtimeEvent('DROP_PENDING_COUNT', { count: 7 });
    expect(store.dropPendingCount).toBe(7);

    store.handleRealtimeEvent('LIBRARY_SCAN_PROGRESS', { libraryId: 'lib-1', scanned: 3, total: 10 });
    expect(store.activeScan).toEqual({ libraryId: 'lib-1', scanned: 3, total: 10, currentFile: undefined });

    expect(store.readerRouteFor('PDF', 'f1', 'w1')).toEqual({
      name: 'reader-pdf',
      params: { fileId: 'f1' },
      query: { workId: 'w1' },
    });
    expect(store.readerRouteFor('CBZ', 'f2', 'w2')).toEqual({
      name: 'reader-comic',
      params: { fileId: 'f2' },
      query: { workId: 'w2' },
    });
    expect(store.readerRouteFor('EPUB', 'f3', 'w3')).toEqual({
      name: 'reader-ebook',
      params: { fileId: 'f3' },
      query: { workId: 'w3' },
    });
    expect(store.readerRouteFor('PHY', null, 'w4')).toEqual({
      name: 'work-detail',
      params: { id: 'w4' },
    });

    vi.stubGlobal(
      'fetch',
      vi.fn().mockImplementation((url: string) =>
        Promise.resolve(
          new Response(url.includes('/drop/files') ? '{"pendingCount":0,"items":[]}' : '[]', {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          }),
        ),
      ),
    );
    store.handleRealtimeEvent('LIBRARY_SCAN_COMPLETED', { libraryId: 'lib-1' });
    expect(store.activeScan).toBeNull();
    vi.unstubAllGlobals();
  });
});
