import { createRoot } from "react-dom/client";
import App from "./App";
import "./styles.css";
import "./chat.css";
import "./workbench.css";
import "./polish.css";

createRoot(document.getElementById("root")!).render(<App />);
