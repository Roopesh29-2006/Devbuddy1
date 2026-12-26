import { Landing } from "../landing/Landing";
import type { Product } from "./ProductBar";

export function HomeView({ onOpen }: { onOpen: (p: Product) => void }) {
  return <Landing onOpen={onOpen} />;
}
