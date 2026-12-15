import { beforeEach, describe, expect, it, vi } from 'vitest';
import { mount, flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createRouter, createMemoryHistory } from 'vue-router';
import { i18n } from '@/i18n';
import SetupWizardView from './SetupWizardView.vue';
import AdminSettingsView from './AdminSettingsView.vue';

function buildRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/setup', name: 'setup', component: SetupWizardView },
      { path: '/', name: 'dashboard', component: { template: '<div>dash</div>' } },
      { path: '/admin/settings', name: 'admin-settings', component: AdminSettingsView },
    ],
  });
}

describe('Phase 0 views', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.restoreAllMocks();
  });

  it('SetupWizardView rejects mismatched passwords before calling API', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);

    const router = buildRouter();
    await router.push('/setup');
    await router.isReady();

    const wrapper = mount(SetupWizardView, {
      global: { plugins: [createPinia(), router, i18n] },
    });

    await wrapper.find('#setup-username').setValue('rootadmin');
    await wrapper.find('#setup-password').setValue('StrongPass123!');
    await wrapper.find('#setup-confirm').setValue('DifferentPass123!');
    await wrapper.find('form').trigger('submit');

    expect(wrapper.find('[role="alert"]').exists()).toBe(true);
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('AdminSettingsView filters settings live by search query', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        new Response(
          JSON.stringify([
            {
              key: 'instance.name',
              category: 'GENERAL',
              type: 'STRING',
              value: 'Yolk',
              defaultValue: 'Yolk',
              description: 'Display name shown in UI header',
              secret: false,
              hasValue: true,
              publicVisible: true,
              allowedValues: [],
              minValue: null,
              maxValue: null,
            },
            {
              key: 'backup.retention_count',
              category: 'BACKUP',
              type: 'INTEGER',
              value: '7',
              defaultValue: '7',
              description: 'Number of scheduled backups retained',
              secret: false,
              hasValue: true,
              publicVisible: false,
              allowedValues: [],
              minValue: 1,
              maxValue: 100,
            },
          ]),
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
      ),
    );

    const router = buildRouter();
    await router.push('/admin/settings');
    await router.isReady();

    const wrapper = mount(AdminSettingsView, {
      global: { plugins: [createPinia(), router, i18n] },
    });
    await flushPromises();

    expect(wrapper.text()).toContain('instance.name');
    expect(wrapper.text()).toContain('backup.retention_count');

    const searchInput = wrapper.find('input[type="search"]');
    await searchInput.setValue('retention');

    expect(wrapper.text()).toContain('backup.retention_count');
    expect(wrapper.text()).not.toContain('instance.name');
  });
});
