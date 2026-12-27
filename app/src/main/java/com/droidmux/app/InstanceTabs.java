package com.droidmux.app;

import android.app.AlertDialog;
import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.termux.terminal.TerminalSession;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The bar above the terminal: on the left a button with the active instance ("Main v"), then one tab per session of
 * that instance, then "+". The button opens the list of instances; an instance is a whole DroidMux (its own sessions,
 * Windows, distros, Trash, plugins), so switching it swaps the tabs and the sidebar list.
 */
final class InstanceTabs {
    private static final int DIALOG_THEME = android.R.style.Theme_Material_Dialog_Alert;
    private static final int GREEN = 0xFF3DDC84;
    private static final int RED = 0xFFE5534B;
    private static final int GREY = 0xFF777777;

    private final MainActivity a;
    private final HorizontalScrollView scroll;
    private final LinearLayout row;
    private Map<Integer, List<Integer>> procs = Collections.emptyMap();
    private boolean busy;
    private boolean polling;
    private android.app.Dialog listDialog;

    private final Runnable poller = new Runnable() {
        @Override
        public void run() {
            if (!polling) return;
            poll();
            row.postDelayed(this, 4000);
        }
    };

    InstanceTabs(MainActivity activity) {
        a = activity;
        scroll = new HorizontalScrollView(a);
        scroll.setBackgroundColor(0xFF161616);
        scroll.setHorizontalScrollBarEnabled(false);
        row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        scroll.addView(row, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    View view() {
        return scroll;
    }

    void start() {
        polling = true;
        row.removeCallbacks(poller);
        row.post(poller);
    }

    void stop() {
        polling = false;
        row.removeCallbacks(poller);
    }

    private void poll() {
        if (busy) return;
        busy = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                final Map<Integer, List<Integer>> m = Inst.processes(a);
                a.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        procs = m;
                        busy = false;
                        refresh();
                    }
                });
            }
        }, "tabs-poll").start();
    }

    private int dp(int v) {
        return (int) (v * a.getResources().getDisplayMetrics().density + 0.5f);
    }

    private int dotColor(int id) {
        List<Integer> p = procs.get(id);
        if (p != null && !p.isEmpty()) return GREEN;
        return Inst.lastCrashed(id) ? RED : GREY;
    }

    private boolean running(int id) {
        List<Integer> p = procs.get(id);
        return p != null && !p.isEmpty();
    }

    /** Rebuilds the bar (a handful of small views). */
    void refresh() {
        final int active = Inst.active(a);
        Inst.Info cur = Inst.find(a, active);
        row.removeAllViews();

        // the instance button
        TextView ib = new TextView(a);
        ib.setText("\u25CF " + (cur == null ? "Main" : cur.name) + " \u25BE");
        ib.setTextSize(14);
        ib.setSingleLine(true);
        ib.setTextColor(0xFFFFFFFF);
        ib.setBackgroundColor(0xFF0F3D28);
        ib.setGravity(Gravity.CENTER_VERTICAL);
        ib.setPadding(dp(12), 0, dp(12), 0);
        ib.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showInstances();
            }
        });
        // colour only the dot
        android.text.SpannableString sp = new android.text.SpannableString(ib.getText());
        sp.setSpan(new android.text.style.ForegroundColorSpan(dotColor(active)), 0, 1, 0);
        ib.setText(sp);
        row.addView(ib, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));

        // one tab per session of this instance
        final TerminalSession shown = a.currentSession();
        for (final TerminalSession s : a.sessionsOf(active)) {
            LinearLayout tab = new LinearLayout(a);
            tab.setOrientation(LinearLayout.HORIZONTAL);
            tab.setGravity(Gravity.CENTER_VERTICAL);
            tab.setPadding(dp(10), 0, dp(2), 0);
            tab.setBackgroundColor(s == shown ? 0xFF2A2A2A : 0xFF161616);

            String label = s.mSessionName == null ? "?" : s.mSessionName;
            label = label.replaceAll(" \\[\\d+\\]$", "");
            if (MainActivity.isWindow(s)) label = "\u25A3 " + label;
            TextView name = new TextView(a);
            name.setText(label);
            name.setTextSize(14);
            name.setSingleLine(true);
            name.setMaxEms(14);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            name.setTextColor(s == shown ? 0xFFFFFFFF : 0xFF999999);
            tab.addView(name);

            TextView x = new TextView(a);
            x.setText("\u2715");
            x.setTextSize(14);
            x.setTextColor(0xFF888888);
            x.setGravity(Gravity.CENTER);
            x.setPadding(dp(10), 0, dp(10), 0);
            x.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    DLog.i("session", "close " + s.mSessionName + " from the tab bar");
                    s.finishIfRunning();
                }
            });
            tab.addView(x, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));

            tab.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    a.switchTo(s);
                }
            });
            tab.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    a.sessionMenu(s);
                    return true;
                }
            });
            row.addView(tab, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
        }

        TextView plus = new TextView(a);
        plus.setText("+");
        plus.setTextSize(20);
        plus.setGravity(Gravity.CENTER);
        plus.setTextColor(GREEN);
        plus.setPadding(dp(16), 0, dp(16), 0);
        plus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                a.newSessionFromDefault();
            }
        });
        row.addView(plus, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
    }

    private void toast(String s) {
        Toast.makeText(a, s, Toast.LENGTH_LONG).show();
    }

    // ------------------------------------------------------------------ the instance list

    private TextView label(String text, int size, int color) {
        TextView t = new TextView(a);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    /** One window card: name, state, a peek at the terminal, and the distros. Tap = open, hold = menu, x = stop. */
    private View card(final Inst.Info in, final int active) {
        final int sessions = a.sessionsOf(in.id).size();
        final boolean on = running(in.id);
        LinearLayout c = new LinearLayout(a);
        c.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(0xFF1B1B1B);
        g.setCornerRadius(dp(14));
        g.setStroke(dp(in.id == active ? 3 : 1), in.id == active ? GREEN : 0xFF3A3A3A);
        c.setBackground(g);
        c.setPadding(dp(10), dp(8), dp(10), dp(8));

        LinearLayout head = new LinearLayout(a);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView dot = label("\u25CF ", 12, dotColor(in.id));
        head.addView(dot);
        TextView name = label(in.name, 16, 0xFFFFFFFF);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (on || sessions > 0) {
            TextView x = label("\u2715", 16, 0xFFBBBBBB);
            x.setPadding(dp(10), dp(4), dp(4), dp(4));
            x.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    close();
                    confirm(I18n.t("tab.stop_ask", in.id, in.name), in, false);
                }
            });
            head.addView(x);
        }
        c.addView(head);

        String state = on ? I18n.t("inst.state_running", procs.get(in.id).size()) : I18n.t("inst.state_stopped");
        c.addView(label("#" + in.id + "  \u00B7  " + sessions + " " + I18n.t("tab.sessions") + "  \u00B7  " + state, 11, 0xFF9A9A9A));

        TextView peek = label(a.previewOf(in.id), 9, 0xFF8FBF8F);
        peek.setTypeface(android.graphics.Typeface.MONOSPACE);
        peek.setMaxLines(6);
        peek.setEllipsize(android.text.TextUtils.TruncateAt.END);
        peek.setBackgroundColor(0xFF0C0C0C);
        peek.setPadding(dp(6), dp(4), dp(6), dp(4));
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        pl.setMargins(0, dp(6), 0, dp(6));
        c.addView(peek, pl);

        List<String> d = InstanceManager.distrosOf(a, in.id);
        TextView foot = label(d.isEmpty() ? "-" : d.toString(), 11, 0xFF777777);
        foot.setSingleLine(true);
        foot.setEllipsize(android.text.TextUtils.TruncateAt.END);
        c.addView(foot);

        c.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                close();
                a.selectInstance(in.id);
            }
        });
        c.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                close();
                menu(in);
                return true;
            }
        });
        return c;
    }

    private View plusCard() {
        LinearLayout c = new LinearLayout(a);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(0xFF121212);
        g.setCornerRadius(dp(14));
        g.setStroke(dp(1), 0xFF3A3A3A);
        c.setBackground(g);
        c.setPadding(dp(8), dp(8), dp(8), dp(8));
        TextView plus = label("+", 44, GREEN);
        plus.setGravity(Gravity.CENTER);
        c.addView(plus, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView cap = label(I18n.t("tab.add_new"), 13, GREEN);
        cap.setGravity(Gravity.CENTER);
        c.addView(cap, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        c.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                close();
                newInstance();
            }
        });
        return c;
    }

    /** Full-screen window switcher: one card per instance, like the tab switcher of a browser. */
    void showInstances() {
        close();
        final int active = Inst.active(a);
        final android.app.Dialog dlg = new android.app.Dialog(a, android.R.style.Theme_Material_NoActionBar);
        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0C0C0C);

        LinearLayout top = new LinearLayout(a);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(16), dp(12), dp(8), dp(8));
        top.addView(label(I18n.t("tab.inst_title"), 20, 0xFFFFFFFF), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView closeBtn = label("\u2715", 22, 0xFFFFFFFF);
        closeBtn.setPadding(dp(14), dp(6), dp(14), dp(6));
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                close();
            }
        });
        top.addView(closeBtn);
        root.addView(top);

        LinearLayout grid = new LinearLayout(a);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setPadding(dp(6), 0, dp(6), dp(6));
        List<View> cards = new ArrayList<>();
        for (Inst.Info in : Inst.list(a)) cards.add(card(in, active));
        cards.add(plusCard());
        for (int k = 0; k < cards.size(); k += 2) {
            LinearLayout r = new LinearLayout(a);
            r.setOrientation(LinearLayout.HORIZONTAL);
            for (int m = 0; m < 2; m++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(190), 1f);
                lp.setMargins(dp(6), dp(6), dp(6), dp(6));
                if (k + m < cards.size()) r.addView(cards.get(k + m), lp);
                else r.addView(new View(a), lp);
            }
            grid.addView(r);
        }
        ScrollView sv = new ScrollView(a);
        sv.addView(grid);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView del = label(I18n.t("tab.add_deleted"), 14, 0xFFAAAAAA);
        del.setGravity(Gravity.CENTER);
        del.setPadding(dp(16), dp(14), dp(16), dp(14));
        del.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                close();
                deletedMenu();
            }
        });
        root.addView(del);
        root.addView(label(I18n.t("tab.inst_hint"), 11, 0xFF666666), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        ((LinearLayout.LayoutParams) root.getChildAt(root.getChildCount() - 1).getLayoutParams()).gravity = Gravity.CENTER_HORIZONTAL;
        root.getChildAt(root.getChildCount() - 1).setPadding(0, 0, 0, dp(10));

        dlg.setContentView(root);
        listDialog = dlg;
        dlg.show();
    }

    private void close() {
        if (listDialog != null) listDialog.dismiss();
        listDialog = null;
    }

    private void newInstance() {
        askName(I18n.t("tab.name_title"), "", new Named() {
            @Override
            public void name(String n) {
                try {
                    int id = Inst.create(a, n.isEmpty() ? null : n);
                    DLog.i("instance-audit", "create " + id + " from the tab bar");
                    a.selectInstance(id);
                } catch (IOException e) {
                    toast(String.valueOf(e.getMessage()));
                }
            }
        });
    }

    private void deletedMenu() {
        final List<Inst.Gone> gone = Inst.gone(a);
        if (gone.isEmpty()) {
            toast(I18n.t("tab.deleted_empty"));
            return;
        }
        String[] rows = new String[gone.size()];
        for (int i = 0; i < rows.length; i++) rows[i] = gone.get(i).id + "  " + gone.get(i).name;
        new AlertDialog.Builder(a, DIALOG_THEME)
                .setTitle(I18n.t("tab.add_deleted"))
                .setItems(rows, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        Inst.Gone g = gone.get(w);
                        try {
                            int id = Inst.restore(a, g);
                            DLog.i("instance-audit", "undelete " + id + " from the tab bar");
                            toast(I18n.t("tab.restored", g.name, id));
                            a.selectInstance(id);
                        } catch (IOException e) {
                            toast(String.valueOf(e.getMessage()));
                        }
                    }
                })
                .setNegativeButton(I18n.t("common.cancel"), null)
                .show();
    }

    // ------------------------------------------------------------------ one tab

    private void menu(final Inst.Info in) {
        List<String> items = new ArrayList<>();
        items.add(I18n.t("tab.menu_info"));
        items.add(I18n.t("tab.menu_rename"));
        items.add(I18n.t("tab.menu_clone"));
        items.add(I18n.t("tab.menu_stop"));
        items.add(I18n.t("tab.menu_kill"));
        if (in.id != 0) items.add(I18n.t("tab.menu_delete"));
        new AlertDialog.Builder(a, DIALOG_THEME)
                .setTitle(in.id + "  " + in.name)
                .setItems(items.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        switch (w) {
                            case 0:
                                info(in);
                                break;
                            case 1:
                                rename(in);
                                break;
                            case 2:
                                toast(I18n.t("tab.clone_hint", in.id));
                                break;
                            case 3:
                                confirm(I18n.t("tab.stop_ask", in.id, in.name), in, false);
                                break;
                            case 4:
                                confirm(I18n.t("tab.kill_ask", in.id, in.name), in, true);
                                break;
                            default:
                                delete(in);
                        }
                    }
                })
                .setNegativeButton(I18n.t("common.cancel"), null)
                .show();
    }

    private interface Named {
        void name(String n);
    }

    private void askName(String title, String initial, final Named done) {
        final EditText et = new EditText(a);
        et.setSingleLine(true);
        et.setText(initial);
        et.setSelection(initial.length());
        new AlertDialog.Builder(a, DIALOG_THEME)
                .setTitle(title)
                .setView(et)
                .setPositiveButton(I18n.t("common.ok"), new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        done.name(et.getText().toString().trim());
                    }
                })
                .setNegativeButton(I18n.t("common.cancel"), null)
                .show();
    }

    private void rename(final Inst.Info in) {
        askName(I18n.t("tab.rename_title", in.id), in.name, new Named() {
            @Override
            public void name(String n) {
                if (!Inst.validName(n)) {
                    toast(I18n.t("inst.bad_name"));
                    return;
                }
                try {
                    Inst.rename(a, in.id, n);
                    DLog.i("instance-audit", "rename " + in.id + " -> " + n + " from the tab bar");
                    refresh();
                } catch (IOException e) {
                    toast(String.valueOf(e.getMessage()));
                }
            }
        });
    }

    private void info(final Inst.Info in) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final long size = Inst.size(Inst.rootOf(a, in.id));
                final List<String> d = InstanceManager.distrosOf(a, in.id);
                final String state = InstanceManager.stateOf(a, in.id, Inst.processes(a));
                final String nit = Inst.nit(a, in.id);
                a.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        new AlertDialog.Builder(a, DIALOG_THEME)
                                .setTitle(in.id + "  " + in.name)
                                .setMessage(I18n.t("tab.info", "files/Apps/" + in.id, Inst.human(size),
                                        d.isEmpty() ? "-" : d.toString(), state, nit))
                                .setPositiveButton(I18n.t("common.ok"), null)
                                .show();
                    }
                });
            }
        }, "tab-info").start();
    }

    private void confirm(String msg, final Inst.Info in, final boolean hard) {
        new AlertDialog.Builder(a, DIALOG_THEME)
                .setMessage(msg)
                .setPositiveButton(I18n.t("common.ok"), new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        stopInstance(in, hard);
                    }
                })
                .setNegativeButton(I18n.t("common.cancel"), null)
                .show();
    }

    /** Stops an instance's processes and sessions (its data stays). Leaving it first when it is the one on screen. */
    private void stopInstance(final Inst.Info in, final boolean hard) {
        if (in.id == Inst.active(a) && in.id != 0) a.selectInstance(0);
        DLog.i("instance-audit", (hard ? "kill " : "stop ") + in.id + " from the tab bar");
        new Thread(new Runnable() {
            @Override
            public void run() {
                InstanceManager.stopInstance(a, in.id, hard);
                a.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        poll();
                        refresh();
                    }
                });
            }
        }, "tab-stop").start();
    }

    private void delete(final Inst.Info in) {
        List<Integer> p = procs.get(in.id);
        if ((p != null && !p.isEmpty()) || a.hasSessions(in.id)) {
            toast(I18n.t("inst.delete_running", in.id));
            return;
        }
        final EditText et = new EditText(a);
        et.setSingleLine(true);
        new AlertDialog.Builder(a, DIALOG_THEME)
                .setTitle(I18n.t("tab.delete_title", in.id, in.name))
                .setMessage(I18n.t("tab.delete_msg", in.name))
                .setView(et)
                .setPositiveButton(I18n.t("common.ok"), new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        if (!et.getText().toString().trim().equals(in.name)) {
                            toast(I18n.t("common.cancelled"));
                            return;
                        }
                        try {
                            Inst.remove(a, in.id);
                            DLog.i("instance-audit", "delete " + in.id + " " + in.name + " from the tab bar");
                            a.selectInstance(0);
                            toast(I18n.t("inst.deleted", in.id, in.name));
                        } catch (IOException e) {
                            toast(String.valueOf(e.getMessage()));
                        }
                    }
                })
                .setNegativeButton(I18n.t("common.cancel"), null)
                .show();
    }
}
