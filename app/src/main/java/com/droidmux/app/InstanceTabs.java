package com.droidmux.app;

import android.app.AlertDialog;
import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The tab bar above the terminal: one tab per opened instance. A tab shows only the sessions of its instance.
 * Closing a tab stops the instance's processes but keeps its data; it can be opened again with "+".
 */
final class InstanceTabs {
    private static final int DIALOG_THEME = android.R.style.Theme_Material_Dialog_Alert;
    private static final int GREEN = 0xFF3DDC84;
    private static final int RED = 0xFFE5534B;
    private static final int GREY = 0xFF777777;

    /** Opened tabs, in order. Static so it survives the activity being recreated. */
    private static final List<Integer> OPEN = new ArrayList<>(Collections.singletonList(0));

    private final MainActivity a;
    private final HorizontalScrollView scroll;
    private final LinearLayout row;
    private Map<Integer, List<Integer>> procs = Collections.emptyMap();
    private boolean busy;
    private boolean polling;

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

    static synchronized void opened(int id) {
        if (!OPEN.contains(id)) OPEN.add(id);
    }

    private static synchronized List<Integer> openCopy() {
        return new ArrayList<>(OPEN);
    }

    private static synchronized void closed(int id) {
        OPEN.remove(Integer.valueOf(id));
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

    /** Rebuilds the tab views (cheap: a handful of small views). */
    void refresh() {
        final int active = Inst.active(a);
        opened(0);
        opened(active);
        row.removeAllViews();
        for (final int id : openCopy()) {
            final Inst.Info in = Inst.find(a, id);
            if (in == null) {
                closed(id);
                continue;
            }
            List<Integer> p = procs.get(id);
            boolean running = p != null && !p.isEmpty();
            LinearLayout tab = new LinearLayout(a);
            tab.setOrientation(LinearLayout.HORIZONTAL);
            tab.setGravity(Gravity.CENTER_VERTICAL);
            tab.setMinimumHeight(dp(40));
            tab.setPadding(dp(10), 0, id == 0 ? dp(10) : dp(2), 0);
            tab.setBackgroundColor(id == active ? 0xFF2A2A2A : 0xFF161616);

            TextView dot = new TextView(a);
            dot.setText("\u25CF ");
            dot.setTextSize(11);
            dot.setTextColor(running ? GREEN : (Inst.lastCrashed(id) ? RED : GREY));
            tab.addView(dot);

            TextView name = new TextView(a);
            name.setText(in.name);
            name.setTextSize(14);
            name.setSingleLine(true);
            name.setTextColor(id == active ? 0xFFFFFFFF : 0xFF999999);
            tab.addView(name);

            if (id != 0) {
                TextView x = new TextView(a);
                x.setText("\u2715");
                x.setTextSize(14);
                x.setTextColor(0xFF888888);
                x.setGravity(Gravity.CENTER);
                x.setPadding(dp(10), 0, dp(10), 0);
                x.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        closeTab(in);
                    }
                });
                tab.addView(x, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
            }
            tab.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    a.selectInstance(id);
                }
            });
            tab.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    menu(in);
                    return true;
                }
            });
            row.addView(tab);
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
                addMenu();
            }
        });
        row.addView(plus, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
    }

    private void toast(String s) {
        Toast.makeText(a, s, Toast.LENGTH_LONG).show();
    }

    // ------------------------------------------------------------------ the + button

    private void addMenu() {
        final List<Inst.Info> closedOnes = new ArrayList<>();
        List<Integer> open = openCopy();
        for (Inst.Info i : Inst.list(a)) if (!open.contains(i.id)) closedOnes.add(i);
        final List<String> rows = new ArrayList<>();
        rows.add(I18n.t("tab.add_new"));
        for (Inst.Info i : closedOnes) rows.add(i.id + "  " + i.name);
        rows.add(I18n.t("tab.add_deleted"));
        new AlertDialog.Builder(a, DIALOG_THEME)
                .setTitle(I18n.t("tab.add_title"))
                .setItems(rows.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        if (w == 0) {
                            askName(I18n.t("tab.name_title"), "", new Named() {
                                @Override
                                public void name(String n) {
                                    try {
                                        int id = Inst.create(a, n.isEmpty() ? null : n);
                                        DLog.i("instance-audit", "create " + id + " from the tab bar");
                                        opened(id);
                                        a.selectInstance(id);
                                    } catch (IOException e) {
                                        toast(String.valueOf(e.getMessage()));
                                    }
                                }
                            });
                        } else if (w == rows.size() - 1) {
                            deletedMenu();
                        } else {
                            Inst.Info i = closedOnes.get(w - 1);
                            opened(i.id);
                            a.selectInstance(i.id);
                        }
                    }
                })
                .setNegativeButton(I18n.t("common.cancel"), null)
                .show();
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
                            opened(id);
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
                                confirm(I18n.t("tab.stop_ask", in.id, in.name), in, false, false);
                                break;
                            case 4:
                                confirm(I18n.t("tab.kill_ask", in.id, in.name), in, true, false);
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
                a.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        new AlertDialog.Builder(a, DIALOG_THEME)
                                .setTitle(in.id + "  " + in.name)
                                .setMessage(I18n.t("tab.info", "files/Apps/" + in.id, Inst.human(size),
                                        d.isEmpty() ? "-" : d.toString(), state))
                                .setPositiveButton(I18n.t("common.ok"), null)
                                .show();
                    }
                });
            }
        }, "tab-info").start();
    }

    private void confirm(String msg, final Inst.Info in, final boolean hard, final boolean closeTab) {
        new AlertDialog.Builder(a, DIALOG_THEME)
                .setMessage(msg)
                .setPositiveButton(I18n.t("common.ok"), new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        stopInstance(in, hard, closeTab);
                    }
                })
                .setNegativeButton(I18n.t("common.cancel"), null)
                .show();
    }

    /** Stops an instance's processes and sessions (data stays). The user is moved to another tab first. */
    private void stopInstance(final Inst.Info in, final boolean hard, final boolean closeTab) {
        if (in.id == Inst.active(a)) {
            List<Integer> open = openCopy();
            int next = 0;
            int at = open.indexOf(in.id);
            for (int k = at - 1; k >= 0; k--) {
                if (open.get(k) != in.id) {
                    next = open.get(k);
                    break;
                }
            }
            if (closeTab || next != in.id) a.selectInstance(next);
        }
        DLog.i("instance-audit", (hard ? "kill " : "stop ") + in.id + " from the tab bar");
        new Thread(new Runnable() {
            @Override
            public void run() {
                InstanceManager.stopInstance(a, in.id, hard);
                a.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (closeTab) closed(in.id);
                        poll();
                        refresh();
                    }
                });
            }
        }, "tab-stop").start();
    }

    private void closeTab(final Inst.Info in) {
        if (in.id == 0) return;
        List<Integer> p = procs.get(in.id);
        boolean busyNow = (p != null && !p.isEmpty()) || a.hasSessions(in.id);
        if (!busyNow) {
            closed(in.id);
            if (in.id == Inst.active(a)) a.selectInstance(0);
            refresh();
            return;
        }
        confirm(I18n.t("tab.close_ask", in.id, in.name), in, false, true);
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
                            closed(in.id);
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
