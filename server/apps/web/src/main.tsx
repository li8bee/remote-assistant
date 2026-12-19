import { createRoot } from 'react-dom/client';
import { Admin } from './Admin';
import { Client } from './Client';
import './styles.css';

const isAdmin = window.location.pathname === '/admin';
createRoot(document.getElementById('root')!).render(<>
  <header className="site-header"><a className="brand" href="/"><span className="brand-mark" aria-hidden="true">▣</span> screen<span className="brand-dot">.</span></a>
    <nav aria-label="Основная навигация"><a href={isAdmin ? '/' : '/admin'}>{isAdmin ? 'Демонстрация экрана' : 'Вход для администратора'} <span aria-hidden="true">↗</span></a></nav></header>
  {isAdmin ? <Admin /> : <Client />}
  <footer>Screen · Передача экрана в реальном времени <span>Вы контролируете демонстрацию</span></footer>
</>);
