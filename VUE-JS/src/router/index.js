import { createRouter, createWebHistory } from 'vue-router'

// Views (σελίδες)
import LoginView from '@/views/LoginView.vue'
import RegisterView from '@/views/RegisterView.vue'
import AdminDashboardView from '@/views/AdminDashboardView.vue'
import UserDashboardView from '@/views/UserDashboardView.vue'
import ApartmentDetailsView from '@/views/ApartmentDetailsView.vue'

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes: [

    // =====================
    // AUTH
    // =====================
    {
      path: '/login',
      name: 'login',
      component: LoginView
    },
    {
      path: '/register',
      name: 'register',
      component: RegisterView
    },

    // =====================
    // DASHBOARDS
    // =====================
    {
      path: '/admin/dashboard',
      name: 'admin-dashboard',
      component: AdminDashboardView,
      meta: { role: 'ADMIN' }
    },
    {
      path: '/dashboard',
      name: 'user-dashboard',
      component: UserDashboardView,
      meta: { role: 'USER' }
    },

    // =====================
    // APARTMENTS
    // =====================
    {
      path: '/apartments/:id',
      name: 'apartment-details',
      component: ApartmentDetailsView
    },
    // =====================
    // BUSINESS PROFILES
    // =====================
    {
      path: '/profile/:userId',
      name: 'business-profile',
      component: () => import('@/views/BusinessProfileView.vue')
    },

    // =====================
    // FALLBACK
    // =====================
    {
      path: '/:pathMatch(.*)*',
      redirect: '/login'
    }
  ]
})

import { auth } from '@/stores/auth'


router.beforeEach(async (to, from, next) => {
  const publicPages = ['/login', '/register']
  const authRequired = !publicPages.includes(to.path)

  // 1. Initial Auth Check if status is unknown
  if (auth.isAuthenticated === false) {
    // Attempt to verify auth, but only if we think we might be logged or if we are going to a protected page
    // Actually, always checking is safer to support "refresh" flow
    await auth.checkAuth()
  }

  // 2. Already Logged In? Redirect away from login/register
  if (publicPages.includes(to.path) && auth.isAuthenticated) {
    if (auth.role === 'ADMIN') {
      return next('/admin/dashboard')
    } else {
      return next('/dashboard')
    }
  }

  // 3. Protected Route? Check Auth
  if (authRequired && !auth.isAuthenticated) {
    return next('/login')
  }

  // 4. Role Guard
  if (to.meta.role) {
    if (to.meta.role === 'ADMIN' && auth.role !== 'ADMIN') {
      // Admin only page, but user is not admin
      // Redirect to user dashboard
      return next('/dashboard')
    }
  }

  next()
})

export default router
