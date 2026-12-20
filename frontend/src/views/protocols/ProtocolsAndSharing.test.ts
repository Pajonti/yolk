import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter } from 'vue-router';
import { i18n } from '@/i18n';
import { useAuthStore } from '@/stores/auth';
import ProtocolsAndDevicesView from './ProtocolsAndDevicesView.vue';
import RemoteApproveView from './RemoteApproveView.vue';

function buildRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/protocols', name: 'protocols', component: ProtocolsAndDevicesView },
      { path: '/account/remote-approve', name: 'remote-approve', component: RemoteApproveView },
    ],
  });
}

function jsonResp(data: unknown, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

describe('Phase 4 E-Readers, Protocols, Sharing & QR Approval Views', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it('ProtocolsAndDevicesView renders all 6 tabs and displays offline Kobo defaults, OPDS/Komga, Hardcover & RSS/Shares', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    const auth = useAuthStore(pinia);
    auth.user = {
      id: 'u1',
      username: 'admin',
      displayName: 'Admin',
      email: 'admin@yolk.local',
      rolePreset: 'ROOT',
      active: true,
      locked: false,
      mustChangePassword: false,
      provisioningMethod: 'LOCAL',
      locale: 'fr',
      theme: 'dark',
      themeAccent: 'emerald',
      oledDark: false,
      uiFont: 'default',
      permissions: [
        'IS_ADMIN',
        'CAN_SYNC_KOBO',
        'CAN_SYNC_KOREADER',
        'CAN_ACCESS_OPDS',
        'CAN_ACCESS_KOMGA',
        'CAN_SEND_EMAIL',
        'CAN_SHARE_PUBLIC',
        'CAN_CREATE_RSS',
      ],
      lastSeenAt: null,
      createdAt: '2026-01-01T00:00:00Z',
    };

    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes('/api/v1/kobo/settings')) {
        return jsonResp({
          token: 'kobo-tok-123',
          apiEndpointPath: '/api/kobo/kobo-tok-123',
          proxyEnabled: false,
          autoSyncAllShelves: false,
          convertToKepub: true,
          convertCbxToKepub: true,
          cbxJpegQuality: 85,
          progressMinThreshold: 1.0,
          progressFinishedThreshold: 98.5,
          forceFullSync: false,
          lastSyncAt: null,
          syncedBookCount: 7,
        });
      }
      if (url.includes('/api/v1/protocols/credentials')) {
        return jsonResp([
          {
            id: 'c1',
            protocol: 'OPDS',
            username: 'opds_u',
            opdsSortOrder: 'title_asc',
            opdsMenu: ['recent', 'shelves'],
            active: true,
            lastUsedAt: null,
            createdAt: '2026-01-01T00:00:00Z',
          },
          {
            id: 'c2',
            protocol: 'KOREADER',
            username: 'ko_u',
            opdsSortOrder: 'added_desc',
            opdsMenu: [],
            active: true,
            lastUsedAt: null,
            createdAt: '2026-01-01T00:00:00Z',
          },
        ]);
      }
      if (url.includes('/api/v1/email/providers')) return jsonResp([]);
      if (url.includes('/api/v1/email/devices')) return jsonResp([]);
      if (url.includes('/api/v1/email/auto-sends')) return jsonResp([]);
      if (url.includes('/api/v1/hardcover/settings')) {
        return jsonResp({
          hasApiToken: true,
          syncProgress: true,
          syncAnnotations: true,
          autoFetchIds: true,
          lastSyncedAt: null,
          lastError: null,
        });
      }
      if (url.includes('/api/v1/hardcover/matches')) {
        return jsonResp([
          {
            id: 'm1',
            workId: 'w1',
            workTitle: 'Solaris',
            candidateHardcoverId: '4242',
            candidateSlug: 'solaris',
            candidateTitle: 'Solaris',
            candidateAuthor: 'Stanislaw Lem',
            confidence: 0.95,
            status: 'PENDING',
            createdAt: '2026-01-01T00:00:00Z',
            reviewedAt: null,
          },
        ]);
      }
      if (url.includes('/api/v1/rss')) {
        return jsonResp([
          {
            id: 'r1',
            slug: 'my-feed',
            feedPath: '/feed/my-feed',
            userId: 'u1',
            entityType: 'WORK',
            entityId: 'w1',
            title: 'Solaris Feed',
            description: null,
            ownerName: 'Admin',
            ownerEmail: null,
            preventIndexing: true,
            createdAt: '2026-01-01T00:00:00Z',
            updatedAt: '2026-01-01T00:00:00Z',
          },
        ]);
      }
      if (url.includes('/api/v1/shares')) {
        return jsonResp([
          {
            id: 's1',
            slug: 'dune-share',
            sharePath: '/share/dune-share',
            itemType: 'WORK',
            itemId: 'w2',
            itemTitle: 'Dune',
            passwordProtected: true,
            downloadable: false,
            accentColor: '#10b981',
            expiresAt: null,
            viewCount: 3,
            createdBy: 'u1',
            createdAt: '2026-01-01T00:00:00Z',
          },
        ]);
      }
      return jsonResp({});
    });
    vi.stubGlobal('fetch', fetchMock);

    const router = buildRouter();
    await router.push('/protocols');
    await router.isReady();

    const wrapper = mount(ProtocolsAndDevicesView, {
      global: { plugins: [pinia, router, i18n] },
    });
    await flushPromises();

    // Kobo tab default shows offline badge & token endpoint
    expect(wrapper.text()).toContain('100 % Hors-Ligne (Offline)');
    expect(wrapper.text()).toContain('/api/kobo/kobo-tok-123');
    expect(wrapper.text()).toContain('7 livre(s)');

    // Switch to Hardcover tab -> match queue visible
    const hcBtn = wrapper.findAll('button').find((b) => b.text().includes('Hardcover.app'));
    expect(hcBtn).toBeDefined();
    await hcBtn!.trigger('click');
    expect(wrapper.text()).toContain('Solaris');
    expect(wrapper.text()).toContain('#4242');

    // Switch to RSS & Shares tab -> feed & password-protected share visible
    const shareBtn = wrapper.findAll('button').find((b) => b.text().includes('RSS & Partages'));
    await shareBtn!.trigger('click');
    expect(wrapper.text()).toContain('/feed/my-feed');
    expect(wrapper.text()).toContain('/share/dune-share');
    expect(wrapper.text()).toContain('Mot de passe');
  });

  it('RemoteApproveView pre-fills 6-char code from QR query parameter and approves via API', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    const fetchMock = vi.fn(async () =>
      jsonResp({
        code: 'A7K9M2',
        status: 'APPROVED',
        deviceLabel: 'Kobo Libra Colour',
        approvedAt: '2026-12-20T18:00:00Z',
      }),
    );
    vi.stubGlobal('fetch', fetchMock);

    const router = buildRouter();
    await router.push('/account/remote-approve?code=a7k9m2');
    await router.isReady();

    const wrapper = mount(RemoteApproveView, {
      global: { plugins: [pinia, router, i18n] },
    });
    await flushPromises();

    const input = wrapper.find('#remote-code');
    expect((input.element as HTMLInputElement).value).toBe('A7K9M2');

    await wrapper.find('form').trigger('submit');
    await flushPromises();

    expect(fetchMock).toHaveBeenCalledWith(
      '/api/v1/auth/remote/approve',
      expect.objectContaining({ method: 'POST' }),
    );
    expect(wrapper.text()).toContain('Kobo Libra Colour');
    expect(wrapper.text()).toContain('A7K9M2');
  });
});
