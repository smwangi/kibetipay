FROM mcr.microsoft.com/playwright:v1.66.1-noble
WORKDIR /checks
COPY package.json package-lock.json ./
RUN npm ci --ignore-scripts --no-audit --no-fund
COPY *.mjs ./
CMD ["npm", "test"]
