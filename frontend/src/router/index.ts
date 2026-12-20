import { createRouter, createWebHistory } from 'vue-router';
import { useAuthStore } from '@/stores/auth';

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/setup',
      name: 'setup',
      component: () => import('@/views/SetupWizardView.vue'),
      meta: { public: true },
    },
    {
      path: '/login',
      name: 'login',
      component: () => import('@/views/LoginView.vue'),
      meta: { public: true },
    },
    // Isolated COOP/COEP PDFium WASM iframe route (ADR-06)
    {
      path: '/pdf-reader-frame',
      name: 'pdf-reader-frame',
      component: () => import('@/views/readers/PdfReaderFrameView.vue'),
    },
    // Fullscreen Web Readers (outside AppShell chrome)
    {
      path: '/read/ebook/:fileId',
      name: 'reader-ebook',
      component: () => import('@/views/readers/EbookReaderView.vue'),
    },
    {
      path: '/read/pdf/:fileId',
      name: 'reader-pdf',
      component: () => import('@/views/readers/PdfReaderView.vue'),
    },
    {
      path: '/read/comic/:fileId',
      name: 'reader-comic',
      component: () => import('@/views/readers/ComicReaderView.vue'),
    },
    {
      path: '/',
      component: () => import('@/layouts/AppShell.vue'),
      children: [
        { path: '', name: 'dashboard', component: () => import('@/views/DashboardView.vue') },
        { path: 'catalog', name: 'catalog', component: () => import('@/views/CatalogView.vue') },
        { path: 'libraries/:id', name: 'library-catalog', component: () => import('@/views/CatalogView.vue') },
        { path: 'unshelved', name: 'unshelved', component: () => import('@/views/CatalogView.vue') },
        { path: 'works/:id', name: 'work-detail', component: () => import('@/views/WorkDetailView.vue') },
        { path: 'series', name: 'series', component: () => import('@/views/SeriesView.vue') },
        { path: 'series/:id', name: 'series-detail', component: () => import('@/views/SeriesView.vue') },
        { path: 'authors', name: 'authors', component: () => import('@/views/ContributorsView.vue') },
        { path: 'authors/:id', name: 'author-detail', component: () => import('@/views/ContributorsView.vue') },
        { path: 'shelves', name: 'shelves', component: () => import('@/views/ShelfView.vue') },
        { path: 'magic-shelves', name: 'magic-shelves', component: () => import('@/views/MagicShelfView.vue') },
        { path: 'drop', name: 'drop', component: () => import('@/views/YolkDropView.vue') },
        { path: 'notebook', name: 'notebook', component: () => import('@/views/NotebookView.vue') },
        { path: 'podcasts', name: 'podcasts', component: () => import('@/views/podcasts/PodcastsView.vue') },
        { path: 'podcasts/:id', name: 'podcast-detail', component: () => import('@/views/podcasts/PodcastDetailView.vue') },
        { path: 'playlists', name: 'playlists', component: () => import('@/views/playlists/PlaylistsView.vue') },
        { path: 'protocols', name: 'protocols', component: () => import('@/views/protocols/ProtocolsAndDevicesView.vue') },
        { path: 'analytics', name: 'analytics', component: () => import('@/views/analytics/AnalyticsView.vue') },
        { path: 'acquisition', name: 'acquisition-activity', component: () => import('@/views/acquisition/AcquisitionActivityView.vue') },
        { path: 'calendar', name: 'calendar', component: () => import('@/views/acquisition/CalendarView.vue') },
        { path: 'discover', name: 'discover', component: () => import('@/views/acquisition/DiscoverView.vue') },
        { path: 'requests', name: 'requests', component: () => import('@/views/acquisition/RequestsView.vue') },
        { path: 'account', name: 'account', component: () => import('@/views/AccountView.vue') },
        { path: 'account/remote-approve', name: 'remote-approve', component: () => import('@/views/protocols/RemoteApproveView.vue') },
        {
          path: 'admin/acquisition',
          name: 'admin-acquisition',
          component: () => import('@/views/acquisition/AdminAcquisitionView.vue'),
        },
        {
          path: 'admin/libraries',
          name: 'admin-libraries',
          component: () => import('@/views/AdminLibrariesView.vue'),
        },
        {
          path: 'admin/pipelines',
          name: 'admin-pipelines',
          component: () => import('@/views/pipelines/PipelinesAndDuplicatesView.vue'),
        },
        {
          path: 'admin/metadata-manager',
          name: 'admin-metadata-manager',
          component: () => import('@/views/metadata/MetadataManagerView.vue'),
        },
        {
          path: 'admin/users',
          name: 'admin-users',
          component: () => import('@/views/AdminUsersView.vue'),
          meta: { requiresAdmin: true },
        },
        {
          path: 'admin/settings',
          name: 'admin-settings',
          component: () => import('@/views/AdminSettingsView.vue'),
          meta: { requiresAdmin: true },
        },
      ],
    },
    {
      path: '/:pathMatch(.*)*',
      redirect: '/',
    },
  ],
});

router.beforeEach(async (to) => {
  const auth = useAuthStore();
  if (!auth.bootstrapped) {
    await auth.bootstrap();
  }

  if (!auth.isInitialized && to.name !== 'setup') {
    return { name: 'setup' };
  }
  if (auth.isInitialized && to.name === 'setup') {
    return auth.isAuthenticated ? { name: 'dashboard' } : { name: 'login' };
  }
  if (!to.meta.public && !auth.isAuthenticated) {
    return { name: 'login', query: { redirect: to.fullPath } };
  }
  if (to.name === 'login' && auth.isAuthenticated) {
    return auth.isRequesterOnly ? { name: 'requests' } : { name: 'dashboard' };
  }
  if (auth.isRequesterOnly && to.name !== 'requests' && to.name !== 'account' && !to.meta.public) {
    return { name: 'requests' };
  }
  if (to.meta.requiresAdmin && !auth.isAdmin) {
    return { name: 'dashboard' };
  }
  return true;
});
