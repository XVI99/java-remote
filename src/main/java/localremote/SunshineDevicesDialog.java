package localremote;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.swing.BorderFactory;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.ListCellRenderer;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

/** Local approval and revocation for the currently owned Sunshine instance. */
final class SunshineDevicesDialog extends JDialog {
    private final SunshineBackend backend;
    private final DefaultListModel<SunshineAdminClient.PendingPairing> pending = new DefaultListModel<>();
    private final DefaultListModel<SunshineAdminClient.Client> paired = new DefaultListModel<>();
    private final JList<SunshineAdminClient.PendingPairing> requests = new JList<>(pending);
    private final JList<SunshineAdminClient.Client> devices = new JList<>(paired);
    private final JButton approve = new JButton("输入配对码");
    private final JButton decline = new JButton("拒绝");
    private final JButton revoke = new JButton("撤销授权");
    private final JLabel status = new JLabel("正在读取");
    private final Timer refreshTimer = new Timer(1500, event -> refresh());
    private boolean busy;

    SunshineDevicesDialog(SunshineManagedDialog owner, SunshineBackend backend) {
        super(owner, "配对设备", ModalityType.MODELESS);
        this.backend = backend;
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        requests.setCellRenderer(renderer(p -> p.name() + " · " + p.address()));
        devices.setCellRenderer(renderer(p -> (p.name().isBlank() ? "已配对设备" : p.name())
                + (p.enabled() ? "" : " · 已禁用")));
        requests.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        devices.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        requests.addListSelectionListener(event -> actions());
        devices.addListSelectionListener(event -> actions());
        status.putClientProperty("html.disable", Boolean.TRUE);

        JPanel body = new JPanel(new BorderLayout(10, 10));
        body.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));
        JPanel columns = new JPanel(new GridLayout(1, 2, 12, 0));
        columns.add(list("待批准", requests, approve, decline));
        columns.add(list("已配对", devices, revoke));
        body.add(columns, BorderLayout.CENTER);
        body.add(status, BorderLayout.SOUTH);
        setContentPane(body);
        setPreferredSize(new Dimension(610, 290));
        pack();
        setLocationRelativeTo(owner);
        approve.addActionListener(event -> approve());
        decline.addActionListener(event -> decline());
        revoke.addActionListener(event -> revoke());
        actions();
        refreshTimer.start();
        refresh();
    }

    private void refresh() {
        if (busy) return;
        run(backend::devices, result -> {
            String pendingId = requests.getSelectedValue() == null ? null : requests.getSelectedValue().id();
            String pairedId = devices.getSelectedValue() == null ? null : devices.getSelectedValue().id();
            pending.clear();
            for (var pair : result.pending()) {
                pending.addElement(pair);
                if (pair.id().equals(pendingId)) requests.setSelectedIndex(pending.size() - 1);
            }
            paired.clear();
            for (var client : result.clients()) {
                paired.addElement(client);
                if (client.id().equals(pairedId)) devices.setSelectedIndex(paired.size() - 1);
            }
            if (status.getText().equals("正在读取")) status.setText(" ");
        });
    }

    private void approve() {
        var selected = requests.getSelectedValue();
        if (selected == null || busy) return;
        JPasswordField pin = new JPasswordField(6);
        JTextField name = new JTextField(selected.name().isBlank() ? "Windows 控制端" : selected.name(), 20);
        JPanel form = new JPanel(new GridLayout(0, 1, 0, 6));
        form.add(new JLabel("控制端显示的四位配对码"));
        form.add(pin);
        form.add(new JLabel("设备名称"));
        form.add(name);
        int answer = JOptionPane.showConfirmDialog(this, form, "批准此配对请求",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        char[] submitted = pin.getPassword();
        pin.setText("");
        if (answer != JOptionPane.OK_OPTION) {
            Arrays.fill(submitted, '\0');
            return;
        }
        status.setText("正在等待控制端完成握手…");
        run(() -> {
            CompletableFuture<SunshineAdminClient.Client> result;
            try { result = backend.approvePairing(selected.id(), submitted, name.getText()); }
            catch (IOException | RuntimeException error) { Arrays.fill(submitted, '\0'); throw error; }
            return result.whenComplete((ignored, error) -> Arrays.fill(submitted, '\0'));
        }, client -> status.setText("已配对 · " + client.name()));
    }

    private void decline() {
        var selected = requests.getSelectedValue();
        if (selected != null && !busy) run(() -> backend.declinePairing(selected.id()), ignored -> status.setText("已拒绝配对。"));
    }

    private void revoke() {
        var selected = devices.getSelectedValue();
        if (selected == null || busy) return;
        if (JOptionPane.showConfirmDialog(this, "撤销所选设备的访问并移除配对？", "撤销授权",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return;
        run(() -> backend.revoke(selected.id()), ignored -> status.setText("已撤销授权并核对配对记录。"));
    }

    @FunctionalInterface
    private interface Request<T> { CompletableFuture<T> start() throws IOException; }

    private <T> void run(Request<T> request, Consumer<T> accept) {
        busy = true;
        actions();
        try {
            request.start().whenComplete((result, failure) -> SwingUtilities.invokeLater(() -> {
                if (!isDisplayable()) return;
                busy = false;
                if (failure == null) accept.accept(result);
                else showError(failure);
                actions();
            }));
        } catch (IOException | RuntimeException failure) {
            busy = false;
            showError(failure);
            actions();
        }
    }

    private void showError(Throwable failure) {
        Throwable cause = failure instanceof CompletionException ? failure.getCause() : failure;
        status.setText(cause.getMessage());
    }

    private void actions() {
        approve.setEnabled(!busy && requests.getSelectedValue() != null);
        decline.setEnabled(approve.isEnabled());
        revoke.setEnabled(!busy && devices.getSelectedValue() != null);
    }

    private static JPanel list(String title, JList<?> list, JButton... actions) {
        JPanel cell = new JPanel(new BorderLayout(4, 6));
        cell.add(new JLabel(title), BorderLayout.NORTH);
        cell.add(new JScrollPane(list), BorderLayout.CENTER);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEADING, 6, 0));
        for (JButton action : actions) buttons.add(action);
        cell.add(buttons, BorderLayout.SOUTH);
        return cell;
    }

    private static <T> ListCellRenderer<T> renderer(Function<T, String> label) {
        var renderer = new DefaultListCellRenderer();
        renderer.putClientProperty("html.disable", Boolean.TRUE);
        return (list, value, index, selected, focus) ->
                renderer.getListCellRendererComponent(list, label.apply(value), index, selected, focus);
    }

    @Override public void dispose() {
        refreshTimer.stop();
        super.dispose();
    }
}
