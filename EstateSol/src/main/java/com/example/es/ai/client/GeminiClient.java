package com.example.es.ai.client;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import com.google.cloud.vertexai.VertexAI;
import com.google.cloud.vertexai.generativeai.*;
import java.util.Base64;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.multipart.MultipartFile;

import com.example.es.ai.dto.PricingResult;
import com.example.es.apartment.entity.Apartment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

// google has some gemini models work for some regions
// in some other regions the same gemini models does not work...
// so for the image generation we use another region, allowing us to use imagen

@Component
public class GeminiClient {

    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final GoogleTokenService tokenService;
    private final String projectId;
    private final String region;

    public GeminiClient(
            @Value("${google.cloud.project-id}") String projectId,
            @Value("${google.cloud.region}") String region,
            GoogleTokenService tokenService,
            ObjectMapper objectMapper) {

        this.projectId = projectId;
        this.region = region;
        this.tokenService = tokenService;
        this.objectMapper = objectMapper;
        this.webClient = WebClient.builder()
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .build();
    }

    public PricingResult calculatePricing(Apartment apartment) {

        // for us to use the gemini pricing model, we need to use the us-central1 region
        String pricingRegion = "us-central1";

        String vertexUrl = String.format(
                "https://%s-aiplatform.googleapis.com/v1/projects/%s/locations/%s/publishers/google/models/gemini-2.5-flash:generateContent",
                pricingRegion, projectId, pricingRegion);

        // creating the prompt for gemini to act like a rela estate expert
        String prompt = String.format("""
                Act as a real estate expert in Greece.
                Apartment: %d sqm, Floor: %d, Area: %s.
                Return ONLY a JSON object (no markdown) with these keys:
                { "rent": number, "sale": number, "renovationCost": number }
                """,
                apartment.getSquareMeters(), apartment.getFloor(),
                apartment.getArea());

        // creating the request body for the vertex ai
        Map<String, Object> requestBody = Map.of(
                "contents", List.of(Map.of(
                        "role", "user",
                        "parts", List.of(Map.of("text", prompt)))),
                "generationConfig", Map.of(
                        "temperature", 0.2,
                        "maxOutputTokens", 2048)); // in order to control bigger requests we need to give a bigger
                                                   // maxOutputTokens as default

        System.out.println(">>> Sending Pricing Request to: " + vertexUrl);

        try {
            String response = webClient.post()
                    .uri(vertexUrl)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenService.getAccessToken())
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block();

            return parsePricing(response);

        } catch (WebClientResponseException e) {
            System.err.println("Vertex Pricing Error (" + e.getStatusCode() + "): " + e.getResponseBodyAsString());
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Pricing failed: " + e.getMessage(), e);
        }
    }

    public String renovateImage(MultipartFile imageFile, String userInstructions) throws IOException {
        return renovateImage(imageFile.getBytes(), imageFile.getContentType(), userInstructions);
    }

    public String renovateImage(byte[] imageBytes, String mimeType, String userInstructions) throws IOException {

        // -------------------------------------------------------------
        // ΒΗΜΑ 1: Gemini (Ο Αρχιτέκτονας) - Φτιάχνει το Prompt
        // -------------------------------------------------------------
        String enhancedPrompt;
        try (VertexAI vertexAi = new VertexAI(projectId, region)) {
            GenerativeModel gemini = new GenerativeModel("gemini-2.5-pro", vertexAi);

            String systemMsg = "You are a professional interior designer. " +
                    "Analyze the input image and write a detailed, descriptive prompt for Imagen (an image generator) to renovate the space shown, adhering to the user's wish. " +
                    "CRITICAL REQUIREMENT: The output prompt must instruct Imagen to preserve the exact camera angle, perspective, spatial layout, walls, windows, doors, and columns of the original room. " +
                    "Focus only on changes to surface finishes (e.g. wall paint, wallpaper, new parquet or marble tiles), modern light fixtures, and contemporary furniture placed in the same locations. " +
                    "Do not suggest changing the architecture or room layout. Output ONLY the detailed prompt text for Imagen, with no introduction or markdown formatting.";

            // Στέλνουμε εικόνα + οδηγίες στο Gemini
            var content = ContentMaker.fromMultiModalData(
                    PartMaker.fromMimeTypeAndData(mimeType, imageBytes),
                    systemMsg + "\nUser Wish: " + userInstructions);

            enhancedPrompt = ResponseHandler.getText(gemini.generateContent(content));
        }

        // -------------------------------------------------------------
        // ΒΗΜΑ 2: Imagen (Ο Μάστορας) - Φτιάχνει την Εικόνα
        // -------------------------------------------------------------

        // Vertex AI Endpoint
        String pricingRegion = "us-central1";
        String vertexUrl = String.format(
                "https://%s-aiplatform.googleapis.com/v1/projects/%s/locations/%s/publishers/google/models/imagen-3.0-capability-001:predict",
                pricingRegion, projectId, pricingRegion); // imagen 3.0-capability is the model that allow us to
                                                          // generate an image using another image

        // Μετατροπή της εικόνας εισόδου σε Base64 για το Imagen
        String base64InputImage = Base64.getEncoder().encodeToString(imageBytes);

        // ΠΡΟΣΟΧΗ: Το Imagen 3 θέλει "referenceImages" και οπωσδήποτε "mimeType"
        Map<String, Object> referenceImageMap = new HashMap<>();
        referenceImageMap.put("referenceId", 1);
        referenceImageMap.put("referenceType", "REFERENCE_TYPE_RAW");

        referenceImageMap.put("referenceImage", Map.of(
                "bytesBase64Encoded", base64InputImage,
                "mimeType", mimeType));

        // Φτιάχνουμε το Instance Map
        Map<String, Object> instanceMap = new HashMap<>();
        instanceMap.put("prompt", enhancedPrompt);
        instanceMap.put("referenceImages", List.of(referenceImageMap));

        Map<String, Object> requestBody = Map.of(
                "instances", List.of(instanceMap),
                "parameters", Map.of(
                        "sampleCount", 1,
                        "aspectRatio", "1:1" // Προαιρετικό, βάλε ό,τι θες
                ));

        // Η κλήση WebClient παραμένει ίδια
        String response;
        try {
            response = webClient.post()
                    .uri(vertexUrl)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokenService.getAccessToken())
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(requestBody)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block();
        } catch (org.springframework.web.reactive.function.client.WebClientResponseException e) {
            System.err.println("Imagen 3 Error: " + e.getResponseBodyAsString());
            throw new RuntimeException("Vertex AI Error: " + e.getStatusCode(), e);
        }

        // Parsing (ίδιο)
        try {
            JsonNode root = objectMapper.readTree(response);
            JsonNode predictions = root.path("predictions");
            if (predictions.isMissingNode() || predictions.isEmpty()) {
                throw new RuntimeException("No predictions. Check logs.");
            }
            // Το Imagen 3 επιστρέφει "bytesBase64Encoded" μέσα στο αντικείμενο
            return predictions.get(0).path("bytesBase64Encoded").asText();
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse Imagen 3 response", e);
        }
    }

    private PricingResult parsePricing(String response) {
        try {
            JsonNode root = objectMapper.readTree(response);
            String jsonText = root.path("candidates").get(0)
                    .path("content").path("parts").get(0)
                    .path("text").asText();

            if (jsonText.startsWith("```")) {
                jsonText = jsonText.replaceAll("^```json", "").replaceAll("^```", "").replaceAll("```$", "").trim();
            }
            return objectMapper.readValue(jsonText, PricingResult.class);
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse Gemini pricing response. Response was: " + response, e);
        }
    }
}
