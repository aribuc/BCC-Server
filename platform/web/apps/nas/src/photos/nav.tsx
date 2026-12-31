/* Sidebar of the photo area. A small file of its own, so it is there before the photo part has loaded. */
import { Archive, Clock3, Copy, Heart, Images, Library, Lock, MapPin, Sparkles, Trash2, Video } from "lucide-react";
import type { NavItem } from "@ui/shell";

export const photosNav: NavItem[] = [
  { to: "/fotos", label: "Fotos", icon: <Images size={18} />, end: true },
  { to: "/fotos/alben", label: "Alben", icon: <Library size={18} />, group: "Sammlungen" },
  { to: "/fotos/favoriten", label: "Favoriten", icon: <Heart size={18} /> },
  { to: "/fotos/videos", label: "Videos", icon: <Video size={18} /> },
  { to: "/fotos/orte", label: "Orte", icon: <MapPin size={18} /> },
  { to: "/fotos/zuletzt", label: "Zuletzt hinzugefügt", icon: <Clock3 size={18} /> },
  { to: "/fotos/archiv", label: "Archiv", icon: <Archive size={18} /> },
  { to: "/fotos/gesperrt", label: "Gesperrter Ordner", icon: <Lock size={18} /> },
  { to: "/fotos/aufraeumen", label: "Aufräumen", icon: <Sparkles size={18} />, group: "" },
  { to: "/fotos/duplikate", label: "Duplikate", icon: <Copy size={18} /> },
  { to: "/fotos/papierkorb", label: "Papierkorb", icon: <Trash2 size={18} /> },
];
