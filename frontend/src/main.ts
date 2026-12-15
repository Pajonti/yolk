import { createApp } from 'vue';
import { createPinia } from 'pinia';
import { VueQueryPlugin } from '@tanstack/vue-query';
import App from './App.vue';
import { router } from './router';
import { i18n } from './i18n';
import './styles/main.css';

const app = createApp(App);
app.use(createPinia());
app.use(VueQueryPlugin);
app.use(i18n);
app.use(router);
app.mount('#app');
