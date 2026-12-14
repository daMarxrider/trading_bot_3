# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 daMarxrider
"""pyqtgraph's right-click menu of a plot, built on the first right-click, not with the plot (#354).

Every ``ViewBox`` builds a ``ViewBoxMenu`` (View All, X axis, Y axis, Mouse Mode) when it's
created: dozens of hidden widgets per plot, hundreds in the app, and every theme switch restyles
each of them. :func:`install` makes pyqtgraph create a :class:`LazyViewBoxMenu` instead, which
builds the real menu the first time anything uses it, so the menu and what it does stay exactly
pyqtgraph's.

(The "Plot Options" submenu can't wait like this: the ``PlotItem`` keeps its settings in that
menu's widgets.)
"""

from __future__ import annotations

import importlib
import weakref

from pyqtgraph.graphicsItems.ViewBox.ViewBoxMenu import ViewBoxMenu

#: the module that creates the menus (the package's ``ViewBox`` class shadows it as an attribute)
_VIEWBOX_MODULE = importlib.import_module("pyqtgraph.graphicsItems.ViewBox.ViewBox")
#: what a ViewBox calls on its menu while nobody has opened it: nothing to do before it's built
_NOT_YET = frozenset(("setViewList", "setParent"))


def _nothing(*_args, **_kwargs) -> None:
    return None


class LazyViewBoxMenu:
    """Stands in for a ``ViewBoxMenu`` until it's needed; then every attribute is the real menu's."""

    def __init__(self, view):
        self._view = weakref.ref(view)  # the menu mustn't keep its plot alive
        self._menu: ViewBoxMenu | None = None

    @property
    def built(self) -> bool:
        return self._menu is not None

    def real(self) -> ViewBoxMenu:
        if self._menu is None:
            view = self._view()
            if view is None:
                raise RuntimeError("the plot of this menu is gone")
            self._menu = ViewBoxMenu(view)
            view.updateViewLists()  # the views to link to, which it skipped so far
        return self._menu

    def __getattr__(self, name):
        if self._menu is None and name in _NOT_YET:
            return _nothing
        return getattr(self.real(), name)


def install() -> None:
    """From now on, new plots get a :class:`LazyViewBoxMenu`. Idempotent."""
    _VIEWBOX_MODULE.ViewBoxMenu = LazyViewBoxMenu
