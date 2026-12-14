package com.pratham.chatbot.service;

import com.pratham.chatbot.dto.MessageListResponse;
import com.pratham.chatbot.dto.MessageRequest;
import com.pratham.chatbot.dto.MessageResponse;
import com.pratham.chatbot.entity.Conversation;
import com.pratham.chatbot.entity.Message;
import com.pratham.chatbot.repository.ConversationRepo;
import com.pratham.chatbot.repository.MessageRepository;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;

import org.springframework.ai.content.Media;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

@Service
public class MessageService {

    private final MessageRepository messageRepository;
    private final ConversationRepo conversationRepo;
    private final ChatClient chatClient;
    private final ChatClient chatClientindependent;
    private final OpenAiService openAiService;
    private final ChatMemory chatMemory;

    @Autowired
    public MessageService(
            MessageRepository messageRepository,
            ConversationRepo conversationRepo,
            @Qualifier("chatclient") ChatClient chatClient,
            @Qualifier("client") ChatClient chatClientindependent,
            OpenAiService openAiService,
            @Autowired(required = false) ChatMemory chatMemory
    ) {
        this.chatClient = chatClient;
        this.messageRepository = messageRepository;
        this.conversationRepo = conversationRepo;
        this.chatClientindependent = chatClientindependent;
        this.openAiService = openAiService;
        this.chatMemory = chatMemory;
    }

    public MessageService(
            MessageRepository messageRepository,
            ConversationRepo conversationRepo,
            ChatClient chatClient,
            ChatClient chatClientindependent,
            OpenAiService openAiService
    ) {
        this(messageRepository, conversationRepo, chatClient, chatClientindependent, openAiService, null);
    }

    public MessageResponse sendMessage(MessageRequest request) {
        String convId = request.getConversationId();
        String textMessage = request.getMessage() != null ? request.getMessage().trim() : "";

        ensureChatMemoryLoaded(convId);

        boolean hasAudio = request.getAudioBase64() != null && !request.getAudioBase64().isBlank();
        boolean hasImage = request.getImageBase64() != null && !request.getImageBase64().isBlank();

        if (hasImage && hasAudio) {
            byte[] audioBytes = decodeBase64(request.getAudioBase64());
            String transcript = openAiService.transcribe(audioBytes, "voice.wav");

            byte[] imageBytes = decodeBase64(request.getImageBase64());
            String mimeType = request.getMimeType() != null ? request.getMimeType() : "image/jpeg";

            String combinedPrompt = textMessage.isEmpty()
                    ? "[Voice Note]: " + transcript
                    : textMessage + "\n[Voice Note]: " + transcript;

            persistUserMessage(convId, combinedPrompt, "multimodal", "data:" + mimeType + ";base64," + request.getImageBase64(), "data:audio/wav;base64," + request.getAudioBase64());

            String visionPrompt = """
The user attached an image and spoke this voice note: "%s"

Please:
1. Directly and accurately answer what the user asked in their voice note regarding this image.
2. In addition, provide a concise summary of the key information visible in the image so follow-up questions can be answered seamlessly.
""".formatted(transcript);

            String describe = openAiService.describeImage(visionPrompt, imageBytes, mimeType);

            String audioReply = null;
            if (request.isGenerateAudio()) {
                byte[] ttsBytes = openAiService.textToSpeech(describe);
                audioReply = "data:audio/wav;base64," + Base64.getEncoder().encodeToString(ttsBytes);
            }

            persistAiMessage(convId, describe, "multimodal", null, audioReply);
            ensureConversationTitle(convId, combinedPrompt);

            if (chatMemory != null && convId != null && !convId.isBlank()) {
                MimeType resolvedMime = mimeType.contains("png") ? MimeTypeUtils.IMAGE_PNG : MimeTypeUtils.IMAGE_JPEG;
                Media media = new Media(resolvedMime, new ByteArrayResource(imageBytes));
                UserMessage userMsgWithMedia = UserMessage.builder()
                        .text(combinedPrompt)
                        .media(media)
                        .build();
                chatMemory.add(convId, List.of(
                        userMsgWithMedia,
                        new AssistantMessage(describe)
                ));
            }

            return MessageResponse.builder()
                    .response(describe)
                    .type("multimodal")
                    .imageUrl("data:" + mimeType + ";base64," + request.getImageBase64())
                    .audioUrl(audioReply)
                    .build();
        }

        if (hasAudio) {
            byte[] audioBytes = decodeBase64(request.getAudioBase64());
            String transcript = openAiService.transcribe(audioBytes, "voice.wav");

            String combinedPrompt = textMessage.isEmpty()
                    ? "[Voice Note]: " + transcript
                    : textMessage + "\n[Voice Note Transcription]: " + transcript;

            persistUserMessage(convId, combinedPrompt, "audio", null, "data:audio/wav;base64," + request.getAudioBase64());

            ChatResponse chatResponse = chatClient.prompt(combinedPrompt)
                    .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, convId))
                    .call()
                    .chatResponse();

            String content = chatResponse.getResult().getOutput().getText();
            String audioReply = null;
            if (request.isGenerateAudio()) {
                byte[] ttsBytes = openAiService.textToSpeech(content);
                audioReply = "data:audio/wav;base64," + Base64.getEncoder().encodeToString(ttsBytes);
            }

            persistAiMessage(convId, content, "audio", null, audioReply);
            ensureConversationTitle(convId, combinedPrompt);

            return MessageResponse.builder()
                    .response(content)
                    .type("audio")
                    .audioUrl(audioReply)
                    .build();
        }

        if (hasImage) {
            byte[] imageBytes = decodeBase64(request.getImageBase64());
            String mimeType = request.getMimeType() != null ? request.getMimeType() : "image/jpeg";
            String prompt = textMessage.isEmpty() ? "Describe this image in detail." : textMessage;

            persistUserMessage(convId, prompt, "image", "data:" + mimeType + ";base64," + request.getImageBase64(), null);

            String visionPrompt;
            if (textMessage.isEmpty()) {
                visionPrompt = "Describe this image in detail, including all visible text, person names, numbers, scores, teams, objects, and visual context.";
            } else {
                visionPrompt = """
The user attached an image with this question/instruction: "%s"

Please:
1. Directly and accurately answer the user's question first.
2. In addition, provide a concise summary of the key information visible in the image (such as person names, titles, scores, statistics, team/organization names, text, and visual elements) so that any follow-up questions can be answered seamlessly.
""".formatted(textMessage);
            }

            String describe = openAiService.describeImage(visionPrompt, imageBytes, mimeType);

            persistAiMessage(convId, describe, "image", null, null);
            ensureConversationTitle(convId, prompt);

            if (chatMemory != null && convId != null && !convId.isBlank()) {
                MimeType resolvedMime = mimeType.contains("png") ? MimeTypeUtils.IMAGE_PNG : MimeTypeUtils.IMAGE_JPEG;
                Media media = new Media(resolvedMime, new ByteArrayResource(imageBytes));
                UserMessage userMsgWithMedia = UserMessage.builder()
                        .text(prompt)
                        .media(media)
                        .build();
                chatMemory.add(convId, List.of(
                        userMsgWithMedia,
                        new AssistantMessage(describe)
                ));
            }

            return MessageResponse.builder()
                    .response(describe)
                    .type("image")
                    .imageUrl("data:" + mimeType + ";base64," + request.getImageBase64())
                    .build();
        }

        if (isImageGenerationIntent(textMessage)) {
            persistUserMessage(convId, textMessage, "text", null, null);
            String promptToGen = cleanImagePrompt(textMessage);
            String imageUrl = openAiService.generateImage(promptToGen);
            String reply = "Here is the image generated for: " + promptToGen;
            persistAiMessage(convId, reply, "image", imageUrl, null);
            ensureConversationTitle(convId, promptToGen);

            if (chatMemory != null && convId != null && !convId.isBlank()) {
                String memoryReply = reply;
                if (imageUrl != null && !imageUrl.startsWith("data:") && imageUrl.length() < 1000) {
                    memoryReply = reply + "\nGenerated Image URL: " + imageUrl;
                }
                chatMemory.add(convId, List.of(
                        new UserMessage(textMessage),
                        new AssistantMessage(memoryReply)
                ));
            }

            return MessageResponse.builder()
                    .response(reply)
                    .type("image")
                    .imageUrl(imageUrl)
                    .build();
        }

        persistUserMessage(convId, textMessage, "text", null, null);

        ChatResponse chatResponse = chatClient.prompt(textMessage)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, convId))
                .call()
                .chatResponse();

        String content = chatResponse.getResult().getOutput().getText();
        String audioReply = null;
        if (request.isGenerateAudio()) {
            byte[] ttsBytes = openAiService.textToSpeech(content);
            audioReply = "data:audio/wav;base64," + Base64.getEncoder().encodeToString(ttsBytes);
        }

        persistAiMessage(convId, content, "text", null, audioReply);
        ensureConversationTitle(convId, textMessage);

        return MessageResponse.builder()
                .response(content)
                .type("text")
                .audioUrl(audioReply)
                .build();
    }

    private void ensureChatMemoryLoaded(String convId) {
        if (chatMemory == null || convId == null || convId.isBlank()) {
            return;
        }
        try {
            List<org.springframework.ai.chat.messages.Message> existing = chatMemory.get(convId);
            if (existing == null || existing.isEmpty()) {
                List<Message> history = messageRepository.findByConversationId(convId);
                if (history != null && !history.isEmpty()) {
                    int start = Math.max(0, history.size() - 20);
                    List<org.springframework.ai.chat.messages.Message> toAdd = new ArrayList<>();
                    for (int i = start; i < history.size(); i++) {
                        Message m = history.get(i);
                        if ("USER".equalsIgnoreCase(m.getRole())) {
                            if ("image".equalsIgnoreCase(m.getType()) && m.getImageUrl() != null && m.getImageUrl().startsWith("data:image")) {
                                try {
                                    byte[] imgBytes = decodeBase64(m.getImageUrl());
                                    MimeType mType = m.getImageUrl().contains("png") ? MimeTypeUtils.IMAGE_PNG : MimeTypeUtils.IMAGE_JPEG;
                                    Media imgMedia = new Media(mType, new ByteArrayResource(imgBytes));
                                    toAdd.add(UserMessage.builder()
                                            .text(m.getMessage())
                                            .media(imgMedia)
                                            .build());
                                } catch (Exception ex) {
                                    toAdd.add(new UserMessage(m.getMessage()));
                                }
                            } else {
                                toAdd.add(new UserMessage(m.getMessage()));
                            }
                        } else {
                            String msgText = m.getMessage();
                            if (msgText != null && msgText.contains("data:image")) {
                                msgText = msgText.replaceAll("data:image/[^;]+;base64,[A-Za-z0-9+/=]+", "[Image Generated]");
                            }
                            toAdd.add(new AssistantMessage(msgText != null ? msgText : ""));
                        }
                    }
                    if (!toAdd.isEmpty()) {
                        chatMemory.add(convId, toAdd);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private boolean isImageGenerationIntent(String text) {
        if (text == null) return false;
        String lower = text.toLowerCase().trim();
        return lower.startsWith("/image ")
                || lower.startsWith("generate image:")
                || lower.startsWith("generate an image of ")
                || lower.startsWith("generate image of ")
                || lower.startsWith("create an image of ")
                || lower.startsWith("draw an image of ")
                || lower.startsWith("draw a picture of ");
    }

    private String cleanImagePrompt(String text) {
        if (text == null) return "";
        String clean = text.trim();
        String lower = clean.toLowerCase();
        if (lower.startsWith("/image ")) {
            clean = clean.substring(7).trim();
        } else if (lower.startsWith("generate image:")) {
            clean = clean.substring(15).trim();
        } else if (lower.startsWith("generate an image of ")) {
            clean = clean.substring(21).trim();
        } else if (lower.startsWith("generate image of ")) {
            clean = clean.substring(18).trim();
        } else if (lower.startsWith("create an image of ")) {
            clean = clean.substring(19).trim();
        } else if (lower.startsWith("draw an image of ")) {
            clean = clean.substring(17).trim();
        } else if (lower.startsWith("draw a picture of ")) {
            clean = clean.substring(18).trim();
        }
        return clean.isEmpty() ? text : clean;
    }

    private byte[] decodeBase64(String raw) {
        String data = raw;
        if (data.contains(",")) {
            data = data.substring(data.indexOf(",") + 1);
        }
        return Base64.getDecoder().decode(data);
    }

    public void persistUserMessage(String conversationId, String content) {
        persistUserMessage(conversationId, content, "text", null, null);
    }

    public void persistUserMessage(String conversationId, String content, String type, String imageUrl, String audioUrl) {
        Message msg = Message.builder()
                .message(content)
                .role("USER")
                .conversationId(conversationId)
                .type(type)
                .imageUrl(imageUrl)
                .audioUrl(audioUrl)
                .build();
        messageRepository.save(msg);
    }

    public void persistAiMessage(String conversationId, String content) {
        persistAiMessage(conversationId, content, "text", null, null);
    }

    public void persistAiMessage(String conversationId, String content, String type, String imageUrl, String audioUrl) {
        Message msg = Message.builder()
                .message(content)
                .role("AI")
                .conversationId(conversationId)
                .type(type)
                .imageUrl(imageUrl)
                .audioUrl(audioUrl)
                .build();
        messageRepository.save(msg);
    }

    public void ensureConversationTitle(String conversationId, String seedMessage) {
        Conversation conversation = conversationRepo.findById(conversationId).orElse(null);

        if (conversation != null && conversation.getTitle() == null) {
            String title = chatClientindependent.prompt()
                    .user("""
                  Generate a short title (maximum 6 words)
                  for this conversation.

                  User message:
                  %s

                  Return ONLY the title.
                  """.formatted(seedMessage))
                    .call()
                    .content();

            conversation.setTitle(title.trim().replaceAll("\"", ""));
            conversationRepo.save(conversation);
        }
    }

    public List<MessageListResponse> fetchMessages(String conversationId) {
        List<Message> list = messageRepository.findByConversationId(conversationId);
        return list.stream()
                .map(res -> MessageListResponse.builder()
                        .role(res.getRole())
                        .message(res.getMessage())
                        .type(res.getType() != null ? res.getType() : "text")
                        .imageUrl(res.getImageUrl())
                        .audioUrl(res.getAudioUrl())
                        .build()
                ).toList();
    }
}
