import React from 'react';
import { createRoot } from 'react-dom/client';
import { act } from 'react';
import { MemoryRouter, Routes, Route } from 'react-router-dom';
import { AuthProvider } from '../context/AuthContext';
import { ProtectedRoute } from '../components/common/ProtectedRoute';

// Tell React this is a test environment so act() works without warnings.
globalThis.IS_REACT_ACT_ENVIRONMENT = true;

let container;
let root;

beforeEach(() => {
  localStorage.clear();
  container = document.createElement('div');
  document.body.appendChild(container);
  root = createRoot(container);
});

afterEach(() => {
  act(() => root.unmount());
  container.remove();
});

// Same shape as App.js: a ProtectedRoute layout route wrapping the private page,
// plus plain pages for /login and /unauthorized so we can see where we ended up.
function renderAt(path, allowedRoles) {
  act(() => {
    root.render(
      <AuthProvider>
        <MemoryRouter initialEntries={[path]}>
          <Routes>
            <Route path="/login" element={<p>login page</p>} />
            <Route path="/unauthorized" element={<p>unauthorized page</p>} />
            <Route element={<ProtectedRoute allowedRoles={allowedRoles} />}>
              <Route path="/admin/dashboard" element={<p>admin dashboard</p>} />
            </Route>
          </Routes>
        </MemoryRouter>
      </AuthProvider>
    );
  });
}

test('redirects to /login when nobody is logged in', () => {
  renderAt('/admin/dashboard', ['ROLE_ADMIN']);

  expect(container.textContent).toBe('login page');
});

test('redirects to /unauthorized when the user role is not allowed', () => {
  localStorage.setItem('user', JSON.stringify({ email: 'reader@example.com', role: 'ROLE_USER' }));

  renderAt('/admin/dashboard', ['ROLE_ADMIN']);

  expect(container.textContent).toBe('unauthorized page');
});

test('shows the page when the user role is allowed', () => {
  localStorage.setItem('user', JSON.stringify({ email: 'admin@example.com', role: 'ROLE_ADMIN' }));

  renderAt('/admin/dashboard', ['ROLE_ADMIN']);

  expect(container.textContent).toBe('admin dashboard');
});
