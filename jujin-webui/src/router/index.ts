import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'

const routes: RouteRecordRaw[] = [
  {
    path: '/',
    name: 'Home',
    component: () => import('../views/HomeView.vue'),
    meta: { keepAlive: true, title: '首页' },
  },
  {
    path: '/login',
    name: 'Login',
    component: () => import('../views/LoginView.vue'),
    meta: { title: '登录', public: true },
  },
  {
    path: '/chat',
    name: 'Chat',
    component: () => import('../views/ChatView.vue'),
    meta: { title: '对话' },
  },
  {
    path: '/backtest',
    name: 'Backtest',
    component: () => import('../views/BacktestView.vue'),
    meta: { title: '回测', capability: 'backtest' },
  },
  {
    path: '/batch',
    name: 'Batch',
    component: () => import('../views/BatchView.vue'),
    meta: { title: '批量', capability: 'batch' },
  },
  {
    path: '/sector',
    name: 'Sector',
    component: () => import('../views/SectorView.vue'),
    meta: { title: '板块', capability: 'sectors' },
  },
  {
    path: '/reports',
    name: 'Reports',
    component: () => import('../views/ReportsView.vue'),
    meta: { title: '准确率报告', capability: 'reports' },
  },
  {
    path: '/reports/saved',
    name: 'SavedReports',
    component: () => import('../views/SavedReportsView.vue'),
    meta: { title: '已存报告', capability: 'reports' },
  },
  {
    path: '/content-index',
    name: 'ContentIndex',
    component: () => import('../views/ContentIndexView.vue'),
    meta: { title: '索引修复记录', capability: 'content_index' },
  },
  {
    path: '/agents',
    name: 'Agents',
    component: () => import('../views/AgentView.vue'),
    meta: { title: 'Agent 角色面' },
  },
  {
    path: '/data',
    name: 'Data',
    component: () => import('../views/DataView.vue'),
    meta: { title: '数据准备', capability: 'data_backfill' },
  },
  {
    path: '/data/sources',
    name: 'DataSources',
    component: () => import('../views/DataSourcesView.vue'),
    meta: { title: '数据源台账', capability: 'data' },
  },
  {
    path: '/monitor',
    name: 'Metrics',
    component: () => import('../views/MetricsView.vue'),
    meta: { title: '监控面板', capability: 'metrics' },
  },
  {
    path: '/settings',
    name: 'Settings',
    component: () => import('../views/SettingsView.vue'),
    meta: { title: '设置', localOnly: true },
  },
  {
    path: '/setup',
    name: 'Setup',
    component: () => import('../views/SetupView.vue'),
    meta: { title: '连接模型', localOnly: true, capability: 'setup' },
  },
  {
    path: '/:pathMatch(.*)*',
    redirect: '/',
  },
]

const router = createRouter({
  history: createWebHistory(),
  routes,
  scrollBehavior() {
    return { top: 0 }
  },
})

router.afterEach((to) => {
  document.title = (to.meta.title as string) || 'jujin Agent'
})

export default router
