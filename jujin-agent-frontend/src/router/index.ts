import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'

const routes: RouteRecordRaw[] = [
  {
    path: '/',
    name: 'Home',
    component: () => import('../views/HomeView.vue'),
    meta: { keepAlive: true, title: '首页' },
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
    meta: { title: '回测' },
  },
  {
    path: '/batch',
    name: 'Batch',
    component: () => import('../views/BatchView.vue'),
    meta: { title: '批量' },
  },
  {
    path: '/sector',
    name: 'Sector',
    component: () => import('../views/SectorView.vue'),
    meta: { title: '板块' },
  },
  {
    path: '/reports',
    name: 'Reports',
    component: () => import('../views/ReportsView.vue'),
    meta: { title: '准确率报告' },
  },
  {
    path: '/reports/saved',
    name: 'SavedReports',
    component: () => import('../views/SavedReportsView.vue'),
    meta: { title: '已存报告' },
  },
  {
    path: '/content-index',
    name: 'ContentIndex',
    component: () => import('../views/ContentIndexView.vue'),
    meta: { title: '索引修复记录' },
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
    meta: { title: '数据准备' },
  },
  {
    path: '/data/sources',
    name: 'DataSources',
    component: () => import('../views/DataSourcesView.vue'),
    meta: { title: '数据源台账' },
  },
  {
    path: '/monitor',
    name: 'Metrics',
    component: () => import('../views/MetricsView.vue'),
    meta: { title: '监控面板' },
  },
  {
    path: '/settings',
    name: 'Settings',
    component: () => import('../views/SettingsView.vue'),
    meta: { title: '设置' },
  },
  {
    path: '/setup',
    name: 'Setup',
    component: () => import('../views/SetupView.vue'),
    meta: { title: '连接模型' },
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
