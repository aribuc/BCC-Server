/* Sidebar of the photo area. A small file of its own, so it is there before the photo part has loaded. */
import { Archive, Clock3, Copy, Heart, Images, Library, Lock, MapPin, Sparkles, Trash2, Video } from "lucide-react";
import type { NavItem } from "@ui/shell";

export const photosNav: NavItem[] = [
  { to: "/fotos", label: "Photos", icon: <Images size={18} />, end: true },
  { to: "/fotos/alben", label: "Albums", icon: <Library size={18} />, group: "Collections" },
  { to: "/fotos/favoriten", label: "Favourites", icon: <Heart size={18} /> },
  { to: "/fotos/videos", label: "Videos", icon: <Video size={18} /> },
  { to: "/fotos/orte", label: "Places", icon: <MapPin size={18} /> },
  { to: "/fotos/zuletzt", label: "Recently added", icon: <Clock3 size={18} /> },
  { to: "/fotos/archiv", label: "Archive", icon: <Archive size={18} /> },
  { to: "/fotos/gesperrt", label: "Locked folder", icon: <Lock size={18} /> },
  { to: "/fotos/aufraeumen", label: "Clean up", icon: <Sparkles size={18} />, group: "" },
  { to: "/fotos/duplikate", label: "Duplicates", icon: <Copy size={18} /> },
  { to: "/fotos/papierkorb", label: "Trash", icon: <Trash2 size={18} /> },
];
