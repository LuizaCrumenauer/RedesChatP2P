package br.ufsm.poli.csi.redes.service;

import br.ufsm.poli.csi.redes.model.Mensagem;
import br.ufsm.poli.csi.redes.model.Usuario;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.SneakyThrows;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class UDPServiceImpl implements UDPService {

    private DatagramSocket socket;
    private Usuario usuario = null;
    private UDPServiceMensagemListener listenerMensagem = null;
    private UDPServiceUsuarioListener usuarioListener = null;

    private final Map<String, Usuario> usuariosOnline = new ConcurrentHashMap<>();

    public UDPServiceImpl() {
        try {
            this.socket = new DatagramSocket(8080);
            new Thread(new EnviarSonda()).start();
            new Thread(new RecebeMensagem()).start();
            new Thread(new RemoveUsuariosInativos()).start();
        } catch (SocketException e) {
            e.printStackTrace();
        }
    }

    private class RemoveUsuariosInativos implements Runnable {
        @Override
        @SneakyThrows
        public void run() {
            while (true) {
                Thread.sleep(5000);
                long tempoAtual = System.currentTimeMillis();

                // (CORREÇÃO FINAL)
                // Usamos um Iterator para iterar sobre o entrySet do mapa.
                // Esta é a forma segura de remover elementos de uma coleção enquanto iteramos sobre ela.
                Iterator<Map.Entry<String, Usuario>> iterator = usuariosOnline.entrySet().iterator();
                while (iterator.hasNext()) {
                    Map.Entry<String, Usuario> entry = iterator.next();
                    Usuario u = entry.getValue();

                    // Se o usuário não envia uma sonda há mais de 30 segundos
                    if (tempoAtual - u.getUltimaSonda() > 30000) {
                        // O método iterator.remove() remove o elemento atual da coleção de forma segura.
                        iterator.remove();
                        if (usuarioListener != null) {
                            // Notifica a UI que o usuário foi removido
                            usuarioListener.usuarioRemovido(u);
                        }
                    }
                }
            }
        }
    }

    @Override
    @SneakyThrows
    public void fimChat(Usuario destinatario) {
        if (destinatario.getEndereco() == null) {
            return;
        }
        Mensagem mensagem = new Mensagem();
        mensagem.setTipoMensagem(Mensagem.TipoMensagem.fim_chat);
        mensagem.setUsuario(usuario.getNome());
        ObjectMapper mapper = new ObjectMapper();
        byte[] bMensagem = mapper.writeValueAsBytes(mensagem);
        DatagramPacket pacote = new DatagramPacket(bMensagem, bMensagem.length, destinatario.getEndereco(), 8080);
        socket.send(pacote);
    }

    private class RecebeMensagem implements Runnable {
        @Override
        @SneakyThrows
        public void run() {
            // Loop infinito para manter a thread ouvindo por novas mensagens
            while (true) {
                // Cria um buffer para armazenar os dados do pacote recebido
                byte[] buffer = new byte[1024];
                DatagramPacket packet = new DatagramPacket(buffer, 1024);
                try {
                    // Fica aguardando (bloqueado) até que um pacote UDP seja recebido na porta do socket
                    socket.receive(packet);

                    // Converte os bytes recebidos em uma String
                    String str = new String(packet.getData(), 0, packet.getLength());
                    // Cria um ObjectMapper para converter o JSON da mensagem em um objeto Java
                    ObjectMapper mapper = new ObjectMapper();
                    Mensagem mensagem = mapper.readValue(str, Mensagem.class);

                    // Ignora mensagens enviadas por mim mesmo para evitar processar minhas próprias sondas
                    if (usuario != null && mensagem.getUsuario().equals(usuario.getNome())) {
                        continue; // Pula para a próxima iteração do loop
                    }

                    // --- Verificação do tipo de mensagem ---

                    // Se a mensagem for uma SONDA de outro usuário
                    if (mensagem.getTipoMensagem() == Mensagem.TipoMensagem.sonda) {

                        // 1. Cria o objeto do usuário que enviou a sonda com os dados recebidos
                        Usuario usuarioRecebido = new Usuario(
                                mensagem.getUsuario(),
                                Usuario.StatusUsuario.valueOf(mensagem.getStatus()),
                                packet.getAddress()
                        );
                        // 2. Atualiza o timestamp para sabermos que este usuário ainda está ativo
                        usuarioRecebido.setUltimaSonda(System.currentTimeMillis());

                        // 3. (CORREÇÃO DA RACE CONDITION)
                        //    Atualiza o usuário na lista e, de forma atômica, pega o valor que estava lá antes.
                        final Usuario usuarioExistente = usuariosOnline.put(usuarioRecebido.getNome(), usuarioRecebido);

                        // 4. Agora, com segurança, podemos notificar a interface sobre a mudança
                        if (usuarioListener != null) {
                            if (usuarioExistente == null) {
                                // Se não existia um valor antigo, significa que o usuário é novo.
                                usuarioListener.usuarioAdicionado(usuarioRecebido);
                            } else {
                                // Se já existia, verificamos se o status dele mudou.
                                if (!usuarioExistente.getStatus().equals(usuarioRecebido.getStatus())) {
                                    usuarioListener.usuarioAlterado(usuarioRecebido);
                                }
                            }
                        }

                        // Se for uma mensagem de chat (individual ou em grupo)
                    } else if (mensagem.getTipoMensagem() == Mensagem.TipoMensagem.msg_individual || mensagem.getTipoMensagem() == Mensagem.TipoMensagem.msg_grupo) {
                        if (listenerMensagem != null) {
                            // Cria um objeto para o remetente e notifica a interface sobre a nova mensagem
                            Usuario remetente = new Usuario(mensagem.getUsuario(), Usuario.StatusUsuario.valueOf(mensagem.getStatus()), packet.getAddress());
                            listenerMensagem.mensagemRecebida(mensagem.getMsg(), remetente, mensagem.getTipoMensagem() == Mensagem.TipoMensagem.msg_grupo);
                        }
                        // Se for uma mensagem de fim de chat
                    } else if (mensagem.getTipoMensagem() == Mensagem.TipoMensagem.fim_chat) {
                        if (listenerMensagem != null) {
                            // Cria um objeto para o remetente e notifica a interface para fechar a aba do chat
                            Usuario remetente = new Usuario(mensagem.getUsuario(), null, packet.getAddress());
                            listenerMensagem.fimChatPelaOutraParte(remetente);
                        }
                    }
                } catch (IOException e) {
                    // Imprime a stack trace em caso de erro de I/O, mas não para a thread
                    e.printStackTrace();
                }
            }
        }
    }


    @SneakyThrows
    @Override
    public void enviarMensagem(String mensagem, Usuario destinatario, boolean chatGeral) {
        Mensagem msg = new Mensagem();
        msg.setUsuario(usuario.getNome());
        msg.setStatus(usuario.getStatus().toString());
        msg.setMsg(mensagem);
        ObjectMapper mapper = new ObjectMapper();
        byte[] bMensagem;
        if (chatGeral) {
            msg.setTipoMensagem(Mensagem.TipoMensagem.msg_grupo);
            bMensagem = mapper.writeValueAsBytes(msg);
            for (int i = 1; i < 255; i++) {
                InetAddress address = InetAddress.getByName("192.168.1." + i);
                DatagramPacket pacote = new DatagramPacket(bMensagem, bMensagem.length, address, 8080);
                socket.send(pacote);
            }
        } else {
            msg.setTipoMensagem(Mensagem.TipoMensagem.msg_individual);
            bMensagem = mapper.writeValueAsBytes(msg);
            DatagramPacket pacote = new DatagramPacket(bMensagem, bMensagem.length, destinatario.getEndereco(), 8080);
            socket.send(pacote);
        }
    }

    private class EnviarSonda implements Runnable {
        @SneakyThrows
        @Override
        public void run() {
            while (true) {
                Thread.sleep(5000);
                if (usuario == null) {
                    continue;
                }
                Mensagem mensagem = new Mensagem();
                mensagem.setTipoMensagem(Mensagem.TipoMensagem.sonda);
                mensagem.setUsuario(usuario.getNome());
                mensagem.setStatus(usuario.getStatus().toString());
                ObjectMapper mapper = new ObjectMapper();
                byte[] bMensagem = mapper.writeValueAsBytes(mensagem);
                for (int i = 1; i < 255; i++) {
                    InetAddress address = InetAddress.getByName("192.168.1." + i);
                    DatagramPacket pacote = new DatagramPacket(bMensagem, bMensagem.length, address, 8080);
                    socket.send(pacote);
                }
            }
        }
    }

    @Override
    public void usuarioAlterado(Usuario usuario) {
        this.usuario = usuario;
    }

    @Override
    public void addListenerMensagem(UDPServiceMensagemListener listener) {
        this.listenerMensagem = listener;
    }

    @Override
    public void addListenerUsuario(UDPServiceUsuarioListener listener) {
        this.usuarioListener = listener;
    }
}
