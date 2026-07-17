package com.example.es.ai.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.springframework.web.reactive.function.client.WebClientResponseException;

import com.example.es.ai.client.GeminiClient;
import com.example.es.ai.dto.PricingResult;
import com.example.es.apartment.entity.Apartment;
import com.example.es.apartment.repository.ApartmentRepository;
import com.example.es.storage.ImageStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AIProcessingService {

    private final GeminiClient geminiClient;
    private final ApartmentRepository apartmentRepository;
    private final ImageStorageService imageStorageService;
    private final FallbackPricingService fallbackPricingService;
    private final AiFeasibilityService aiFeasibilityService;
    private static final Logger log = LoggerFactory.getLogger(AIProcessingService.class);

    public AIProcessingService(GeminiClient geminiClient,
            ApartmentRepository apartmentRepository,
            ImageStorageService imageStorageService,
            FallbackPricingService fallbackPricingService,
            AiFeasibilityService aiFeasibilityService) {

        this.geminiClient = geminiClient;
        this.apartmentRepository = apartmentRepository;
        this.imageStorageService = imageStorageService;
        this.fallbackPricingService = fallbackPricingService;
        this.aiFeasibilityService = aiFeasibilityService;
    }

    // main class for processing the apartment with ai,
    // this class is called when apartment is being created
    @Async
    @Transactional
    public void processApartment(Long apartmentId) {
        Apartment apartment = apartmentRepository.findById(apartmentId)
                .orElseThrow(() -> new RuntimeException("Apartment not found: " + apartmentId));

        AiFeasibilityService.FeasibilityResult feasibility = aiFeasibilityService.evaluate(apartment);

        if (feasibility.getStatus() == AiFeasibilityService.FeasibilityStatus.UNFEASIBLE) {
            apartment.setEstimatedCost("UNFEASIBLE: " + feasibility.getMessage());
            apartment.setEstimatedRent(0.0);
            apartment.setEstimatedPrice(0.0);
            apartment.setAiProcessed(true);
            apartmentRepository.save(apartment);
            log.info("Apartment renovation feasibility check returned UNFEASIBLE. Blocking AI processing.");
            return;
        }

        // Set estimated cost to the feasibility message or calculated baseline
        if (apartment.getBudget() != null) {
            apartment.setEstimatedCost(apartment.getBudget() + " € (Προϋπολογισμός Ιδιοκτήτη)");
        } else {
            apartment.setEstimatedCost(feasibility.getEstimatedCost() + " € (" + feasibility.getMessage() + ")");
        }

        // starting out find the prices for this specific apartment using ai,
        // geminiclient is called
        try {
            PricingResult pricing = geminiClient.calculatePricing(apartment);

            apartment.setEstimatedRent(pricing.getRent());
            apartment.setEstimatedPrice(pricing.getSale());
            // if user didn't specify a budget, let gemini's cost estimate override the baseline
            if (apartment.getBudget() == null && pricing.getRenovationCost() != null) {
                apartment.setEstimatedCost(pricing.getRenovationCost() + " € (AI Estimate)");
            }
            // catch the errors, if it catch an error then use some fallback pricing
            // for the apartment to have some pricing even if it is not in realtime
        } catch (WebClientResponseException.TooManyRequests e) {

            log.warn("429 from Gemini. Using fallback pricing.");

            PricingResult fallback = fallbackPricingService.calculate(apartment);

            apartment.setEstimatedRent(fallback.getRent());
            apartment.setEstimatedPrice(fallback.getSale());

        } catch (Exception e) {

            log.error("AI pricing failed completely. Reason: " + e.getMessage(), e);

            PricingResult fallback = fallbackPricingService.calculate(apartment);

            apartment.setEstimatedRent(fallback.getRent());
            apartment.setEstimatedPrice(fallback.getSale());
        }

        // generate image independently of pricing success/failure
        generateRenovatedImage(apartment);

        apartment.setAiProcessed(true);
        apartmentRepository.save(apartment);
    }

    // we use the vertex ai from google to generate image
    private void generateRenovatedImage(Apartment apartment) {
        try {
            log.info("Generating renovated image via Google Vertex AI (Imagen)...");

            AiFeasibilityService.FeasibilityResult feasibility = aiFeasibilityService.evaluate(apartment);

            // enhance prompt with the customized prompt modifier from our feasibility check
            String prompt = "modern apartment renovation, " +
                    feasibility.getAiPromptModifier() + ", " +
                    apartment.getSquareMeters() + " sqm";

            // checking if image exists
            String imagePath = apartment.getImagePath();
            if (imagePath == null || imagePath.isEmpty()) {
                log.warn("Skipping renovation: No image found for apartment {}", apartment.getId());
                return;
            }

            Path path = Paths.get(imagePath);
            if (!Files.exists(path)) {
                // try looking in uploads directory if relative path
                path = Paths.get("uploads").resolve(imagePath);
                if (!Files.exists(path)) {
                    log.warn("Skipping renovation: Image file not found at {}", imagePath);
                    return;
                }
            }

            byte[] imageBytes = Files.readAllBytes(path);
            String mimeType = Files.probeContentType(path);
            if (mimeType == null) {
                mimeType = "image/jpeg"; // default fallback for the mime type
            }

            String base64Image = geminiClient.renovateImage(imageBytes, mimeType, prompt);

            // allow filename to be just a unique name, ImageStorageService handles path
            String filename = "renovated_" + apartment.getId() + ".png";
            String savedPath = imageStorageService.saveBase64Image(base64Image, filename);

            apartment.setRenovatedImagePath(savedPath);
            log.info("Saved Vertex AI image to: {}", savedPath);

        } catch (Exception e) {
            log.error("Failed to generate Vertex AI image, using local fallback", e);
            try {
                java.io.File dir = new java.io.File("uploads");
                if (dir.exists() && dir.isDirectory()) {
                    java.io.File[] files = dir.listFiles((d, name) -> name.startsWith("renovated_") && name.endsWith(".png"));
                    if (files != null && files.length > 0) {
                        int index = (int) (apartment.getId() % files.length);
                        java.io.File file = files[index];
                        String relativePath = "uploads/" + file.getName();
                        apartment.setRenovatedImagePath(relativePath);
                        log.info("Vertex AI image generation failed/not configured. Falling back to existing image: {}", relativePath);
                    }
                }
            } catch (Exception ex) {
                log.error("Failed to set fallback renovated image", ex);
            }
        }
    }
}
