import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { BrowserRouter } from "react-router-dom";
import "@ui/theme.css";
import "./nas.css";
import { ToastProvider } from "@ui/components";
import { applyTheme } from "@ui/theme";
import { markApp } from "@ui/app";
import { keepFresh } from "./fresh";
import App from "./App";

applyTheme();
markApp();
keepFresh();
// no banner "Installieren" from the browser: Android has its own BCC app, and the menu of the browser still offers it
window.addEventListener("beforeinstallprompt", (e) => e.preventDefault());

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <BrowserRouter>
      <ToastProvider>
        <App />
      </ToastProvider>
    </BrowserRouter>
  </StrictMode>,
);
